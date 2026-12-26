package com.akinachan.mipayhce.xposed.adapter.hyperos3.wallet

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.location.Location
import android.os.Bundle
import android.os.Parcelable
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.RemoteViews
import android.widget.TextView
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.BalanceOverlayData
import com.akinachan.mipayhce.xposed.core.port.TransactionResultData
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal class HyperOs3KitUiHook(private val module: XposedModule) {

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var hostClassLoader: ClassLoader? = null

    @Volatile
    private var eventListener: WalletEventListener? = null

    @Volatile
    private var activeFragmentRef: WeakReference<Any>? = null

    private val pendingForegroundResults = ConcurrentHashMap<String, TransactionResultData>()

    fun install(classLoader: ClassLoader, listener: WalletEventListener) {
        hostClassLoader = classLoader
        eventListener = listener

        hookContextCapture(classLoader, listener)
        hookSwitchCardFragmentLifecycle(classLoader, listener)
        hookBalanceRendering(classLoader, listener)
        hookRechargeButtonClick(classLoader, listener)
        hookUploadHciEventGuard(classLoader, listener)
        hookShowHciResult(classLoader, listener)
        hookSimpleSwipeNotification(classLoader, listener)
    }

    fun updateCardBalanceUi(cardId: String, overlay: BalanceOverlayData?) {
        val listener = eventListener ?: return
        handleBalanceUpdated(
            listener = listener,
            changedCardId = cardId,
            overlayLookup = { aid -> if (aid == cardId) overlay else listener.getBalanceOverlay(aid) }
        )
    }

    fun syncBalanceOverlaysUi(overlays: Map<String, BalanceOverlayData>) {
        val listener = eventListener ?: return
        handleBalanceUpdated(
            listener = listener,
            changedCardId = null,
            overlayLookup = { aid -> overlays[aid] ?: listener.getBalanceOverlay(aid) }
        )
    }

    fun showTransactionResultUi(result: TransactionResultData): Boolean {
        val classLoader = hostClassLoader ?: return false
        val listener = eventListener ?: return false
        val fragment = activeFragmentRef?.get()
        if (fragment != null &&
            isFragmentForegroundActive(fragment) &&
            stackListContainsAid(fragment, result.cardId)
        ) {
            val ctx = resolveFragmentContext(fragment) ?: appContext
            val hciEventInfo = buildSyntheticHciEventInfo(classLoader, ctx, listener, result)
            if (hciEventInfo != null && showInForeground(fragment, result, hciEventInfo)) {
                return true
            }
        }

        return showInBackground(classLoader, listener, result)
    }

    private fun hookContextCapture(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val appOnCreate = Application::class.java.getDeclaredMethod("onCreate")
            module.hook(appOnCreate).intercept { chain ->
                val result = chain.proceed()
                val app = chain.thisObject as? Application
                if (app != null) {
                    captureContext(app, listener)
                }
                result
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to hook Application.onCreate", t)
        }

        try {
            val managerClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val cacheLauncherClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager\$CacheLauncher")
            val getAll = managerClass.getDeclaredMethod("getAll", cacheLauncherClass)
            module.hook(getAll).intercept { chain ->
                val ctx = ReflectUtils.getField(chain.thisObject, "mContext") as? Context
                if (ctx != null) {
                    captureContext(ctx, listener)
                }
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to hook CardInfoManager.getAll context capture", t)
        }
    }

    private fun hookSwitchCardFragmentLifecycle(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val fragmentClass = classLoader.loadClass(CLASS_SWITCH_CARD_FRAGMENT)

            val onViewCreated = findMethod(
                fragmentClass,
                METHOD_ON_VIEW_CREATED,
                View::class.java,
                Bundle::class.java
            )
            if (onViewCreated != null) {
                module.hook(onViewCreated).intercept { chain ->
                    val result = chain.proceed()
                    val fragment = chain.thisObject
                    if (fragment != null) {
                        activeFragmentRef = WeakReference(fragment)
                        val ctx = resolveFragmentContext(fragment) ?: (chain.getArg(0) as? View)?.context
                        if (ctx != null) {
                            captureContext(ctx, listener)
                        }
                    }
                    result
                }
            } else {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "TsmKit: missing $CLASS_SWITCH_CARD_FRAGMENT.$METHOD_ON_VIEW_CREATED(View, Bundle)"
                )
            }

            val onDestroyView = findMethod(fragmentClass, "onDestroyView")
            if (onDestroyView != null) {
                module.hook(onDestroyView).intercept { chain ->
                    val fragment = chain.thisObject
                    if (fragment != null && activeFragmentRef?.get() === fragment) {
                        activeFragmentRef = null
                    }
                    chain.proceed()
                }
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "TsmKit: failed to hook SwitchCardFragment lifecycle", t)
        }
    }

    private fun hookBalanceRendering(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val fragmentClass = classLoader.loadClass(CLASS_SWITCH_CARD_FRAGMENT)

            val updateBalance = findMethod(fragmentClass, METHOD_UPDATE_BALANCE, java.lang.Boolean.TYPE)
            if (updateBalance != null) {
                module.hook(updateBalance).intercept { chain ->
                    val show = (chain.getArg(0) as? Boolean) == true
                    if (!show) {
                        return@intercept chain.proceed()
                    }
                    val fragment = chain.thisObject ?: return@intercept chain.proceed()
                    val stackItem = ReflectUtils.getField(fragment, FIELD_ACTIVE_STACK_ITEM)
                        ?: return@intercept chain.proceed()
                    val cardStack = ReflectUtils.getField(fragment, FIELD_CARD_STACK_VIEW)
                        ?: return@intercept chain.proceed()
                    if (isCardStackPoppedUp(cardStack)) {
                        return@intercept chain.proceed()
                    }
                    val cardInfo = extractCardInfo(stackItem) ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    if (!listener.isVirtualCard(aid)) {
                        return@intercept chain.proceed()
                    }

                    val container = getFieldAny(fragment, FIELDS_BALANCE_CONTAINER) as? View
                        ?: return@intercept chain.proceed()
                    val overlay = listener.getBalanceOverlay(aid!!)
                    if (overlay == null) {
                        container.clearAnimation()
                        container.visibility = View.INVISIBLE
                        return@intercept null
                    }

                    renderBalanceOverlay(
                        fragment = fragment,
                        cardStack = cardStack,
                        cardInfo = cardInfo,
                        container = container,
                        overlay = overlay
                    )
                    null
                }
            } else {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "TsmKit: missing $CLASS_SWITCH_CARD_FRAGMENT.$METHOD_UPDATE_BALANCE(boolean)"
                )
            }

            val toggleFlipUi = findMethod(fragmentClass, METHOD_TOGGLE_FLIP_UI)
            if (toggleFlipUi != null) {
                module.hook(toggleFlipUi).intercept { chain ->
                    val result = chain.proceed()
                    val fragment = chain.thisObject ?: return@intercept result
                    enforceSyntheticRechargeVisibility(fragment, listener)
                    result
                }
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "TsmKit: failed to hook balance rendering", t)
        }
    }

    private fun renderBalanceOverlay(
        fragment: Any,
        cardStack: Any,
        cardInfo: Any,
        container: View,
        overlay: BalanceOverlayData
    ) {
        ReflectUtils.setField(cardInfo, "mCardBalance", clampIntFen(overlay.balanceFen))

        val wasVisible = container.visibility == View.VISIBLE
        val ctx = resolveFragmentContext(fragment) ?: container.context

        val bottomY = invokeCardStackBottomY(cardStack)
        if (bottomY != null) {
            container.y = bottomY + getDimension(ctx, "switch_card_view_margin_bottom")
        }
        container.visibility = View.VISIBLE

        applyBalanceBlur(ctx, container)

        (getFieldAny(fragment, FIELDS_BALANCE_TEXT_LAYOUT) as? View)?.visibility = View.VISIBLE
        (getFieldAny(fragment, FIELDS_POST_PAID_LAYOUT) as? View)?.visibility = View.GONE
        (getFieldAny(fragment, FIELDS_BALANCE_TIPS) as? View)?.visibility = View.GONE

        val balanceText = getFieldAny(fragment, FIELDS_BALANCE_TEXT) as? TextView
        balanceText?.text = formatBalanceReminder(ctx, overlay.balanceFen)

        val rechargeButton = getFieldAny(fragment, FIELDS_RECHARGE_BUTTON) as? Button
        if (rechargeButton != null) {
            val rechargeResId = resId(ctx, "recharge", "string")
            if (rechargeResId != 0) {
                rechargeButton.setText(rechargeResId)
            }
            val isTiny = invokeIsFlipTinyScreen(fragment)
            rechargeButton.visibility = if (overlay.showRechargeButton && !isTiny) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }

        if (!wasVisible) {
            invokeFadeInView(fragment, container)
        }
    }

    private fun enforceSyntheticRechargeVisibility(fragment: Any, listener: WalletEventListener) {
        val stackItem = ReflectUtils.getField(fragment, FIELD_ACTIVE_STACK_ITEM) ?: return
        val cardInfo = extractCardInfo(stackItem) ?: return
        val aid = ReflectUtils.getField(cardInfo, "mAid") as? String ?: return
        if (!listener.isVirtualCard(aid)) return

        val rechargeButton = getFieldAny(fragment, FIELDS_RECHARGE_BUTTON) as? Button ?: return
        val overlay = listener.getBalanceOverlay(aid)
        val isTiny = invokeIsFlipTinyScreen(fragment)
        rechargeButton.visibility = if (overlay != null && overlay.showRechargeButton && !isTiny) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun handleBalanceUpdated(
        listener: WalletEventListener,
        changedCardId: String?,
        overlayLookup: (String) -> BalanceOverlayData?
    ) {
        val fragment = activeFragmentRef?.get() ?: return

        // Mirror overlay balance into matching CardInfo items in the stack list
        val stackList = getFieldAny(fragment, FIELDS_STACK_LIST) as? List<*>
        if (stackList != null) {
            for (item in stackList) {
                val cardInfo = extractCardInfo(item) ?: continue
                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String ?: continue
                if (!listener.isVirtualCard(aid)) continue
                if (changedCardId != null && changedCardId != aid) continue
                overlayLookup(aid)?.let { overlay ->
                    ReflectUtils.setField(cardInfo, "mCardBalance", clampIntFen(overlay.balanceFen))
                }
            }
        }

        if (!isFragmentViewReady(fragment)) return
        if (getBooleanFieldAny(fragment, FIELDS_SHOWING_RESULT)) return
        if (getBooleanFieldAny(fragment, FIELDS_PAYING_FLAG)) return

        val cardStack = ReflectUtils.getField(fragment, FIELD_CARD_STACK_VIEW) ?: return
        if (isCardStackPoppedUp(cardStack)) return

        val activeStackItem = ReflectUtils.getField(fragment, FIELD_ACTIVE_STACK_ITEM) ?: return
        val activeCardInfo = extractCardInfo(activeStackItem) ?: return
        val activeAid = ReflectUtils.getField(activeCardInfo, "mAid") as? String ?: return
        if (!listener.isVirtualCard(activeAid)) return
        if (changedCardId != null && changedCardId != activeAid) return

        val container = getFieldAny(fragment, FIELDS_BALANCE_CONTAINER) as? View ?: return
        val overlay = overlayLookup(activeAid)
        val wasVisible = container.visibility == View.VISIBLE
        val shouldBeVisible = overlay != null

        if (wasVisible && shouldBeVisible) {
            // In-place update without re-triggering fade animation
            ReflectUtils.setField(activeCardInfo, "mCardBalance", clampIntFen(overlay!!.balanceFen))
            val ctx = resolveFragmentContext(fragment) ?: container.context
            (getFieldAny(fragment, FIELDS_BALANCE_TEXT) as? TextView)?.text =
                formatBalanceReminder(ctx, overlay.balanceFen)
            val isTiny = invokeIsFlipTinyScreen(fragment)
            (getFieldAny(fragment, FIELDS_RECHARGE_BUTTON) as? Button)?.visibility =
                if (overlay.showRechargeButton && !isTiny) View.VISIBLE else View.GONE
        } else if (wasVisible != shouldBeVisible) {
            try {
                findMethod(fragment.javaClass, METHOD_UPDATE_BALANCE, java.lang.Boolean.TYPE)
                    ?.invoke(fragment, true)
                findMethod(fragment.javaClass, METHOD_REPOSITION_FINGER_LAYER)
                    ?.invoke(fragment)
                val swipeResView = ReflectUtils.getField(fragment, FIELD_SWIPE_RESOURCES_VIEW) as? View
                if (swipeResView != null && swipeResView.visibility == View.VISIBLE) {
                    findMethod(fragment.javaClass, METHOD_REPOSITION_SWIPE_RESOURCES, View::class.java)
                        ?.invoke(fragment, swipeResView)
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: live balance layout refresh failed", t)
            }
        }
    }

    private fun hookRechargeButtonClick(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val fragmentClass = classLoader.loadClass(CLASS_SWITCH_CARD_FRAGMENT)
            val listenerClass = classLoader.loadClass(CLASS_RECHARGE_CLICK_LISTENER)
            val onValidClick = findMethod(listenerClass, "b", View::class.java) ?: return

            module.hook(onValidClick).intercept { chain ->
                val clickListener = chain.thisObject ?: return@intercept chain.proceed()
                val fragment = resolveOuterFragment(clickListener, fragmentClass)
                    ?: return@intercept chain.proceed()
                val stackItem = ReflectUtils.getField(fragment, FIELD_ACTIVE_STACK_ITEM)
                    ?: return@intercept chain.proceed()
                val cardInfo = extractCardInfo(stackItem) ?: return@intercept chain.proceed()
                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                if (!listener.isVirtualCard(aid)) {
                    return@intercept chain.proceed()
                }

                val ctx = resolveFragmentContext(fragment)
                    ?: (chain.getArg(0) as? View)?.context
                    ?: appContext
                listener.onRechargeButtonClicked(ctx, aid!!)
                null
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "TsmKit: failed to hook recharge button click", t)
        }
    }

    private fun hookUploadHciEventGuard(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val workerClass = classLoader.loadClass(CLASS_UPLOAD_HCI_EVENT_WORKER)
            val hciClass = classLoader.loadClass(CLASS_HCI_EVENT_INFO)
            val cardInfoClass = classLoader.loadClass(CLASS_CARD_INFO)
            val uploadMethod = workerClass.getDeclaredMethod(
                METHOD_UPLOAD_HCI_EVENT,
                Context::class.java,
                hciClass,
                cardInfoClass,
                Location::class.java
            )
            module.hook(uploadMethod).intercept { chain ->
                val hciEventInfo = chain.getArg(1)
                val cardInfo = chain.getArg(2)
                val cardAid = cardInfo?.let { ReflectUtils.getField(it, "mAid") as? String }
                val hciAid = invokeHciGetAid(hciEventInfo)
                if (listener.isVirtualCard(cardAid) || listener.isVirtualCard(hciAid)) {
                    return@intercept null
                }
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to hook UploadHciEventWorker guard", t)
        }
    }

    private fun hookShowHciResult(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val fragmentClass = classLoader.loadClass(CLASS_SWITCH_CARD_FRAGMENT)
            val hciClass = classLoader.loadClass(CLASS_HCI_EVENT_INFO)
            val showMethod = findMethod(fragmentClass, METHOD_SHOW_HCI_RESULT, hciClass) ?: return

            module.hook(showMethod).intercept { chain ->
                val result = chain.proceed()
                val fragment = chain.thisObject ?: return@intercept result
                val hciEventInfo = chain.getArg(0) ?: return@intercept result
                val aid = invokeHciGetAid(hciEventInfo)
                if (!listener.isVirtualCard(aid)) {
                    return@intercept result
                }

                val meta = pendingForegroundResults.remove(aid)
                    ?: extractKitMetaFromHci(hciEventInfo, aid!!)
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
            val topSlideView = ReflectUtils.getField(fragment, FIELD_TOP_SLIDE_VIEW) as? View ?: return
            val ctx = resolveFragmentContext(fragment) ?: topSlideView.context

            val tradeAmountId = resId(ctx, "trade_amount", "id")
            val tradeAmountSymbolId = resId(ctx, "trade_amount_symbol", "id")
            val tradeStatusId = resId(ctx, "trade_status", "id")

            val tradeAmount = if (tradeAmountId != 0) topSlideView.findViewById<TextView>(tradeAmountId) else null
            val tradeAmountSymbol = if (tradeAmountSymbolId != 0) {
                topSlideView.findViewById<TextView>(tradeAmountSymbolId)
            } else {
                null
            }
            val tradeStatus = if (tradeStatusId != 0) topSlideView.findViewById<TextView>(tradeStatusId) else null

            if (req.hasAmount) {
                tradeAmount?.text = formatYuan(req.amountFen)
                tradeAmount?.visibility = View.VISIBLE
                tradeAmountSymbol?.visibility = View.VISIBLE
            } else {
                tradeAmount?.visibility = View.GONE
                tradeAmountSymbol?.visibility = View.GONE
            }

            if (tradeStatus != null) {
                tradeStatus.text = req.message.ifBlank { defaultTransactionStatus(ctx, req.success) }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to decorate foreground transaction result", t)
        }
    }

    private fun showInForeground(fragment: Any, req: TransactionResultData, hciEventInfo: Any): Boolean {
        return try {
            pendingForegroundResults[req.cardId] = req
            val topSlideView = ReflectUtils.getField(fragment, FIELD_TOP_SLIDE_VIEW)
            if (topSlideView != null) {
                try {
                    findMethod(topSlideView.javaClass, "b")?.invoke(topSlideView)
                } catch (_: Throwable) {
                }
            }
            val showMethod = findMethod(
                fragment.javaClass,
                METHOD_SHOW_HCI_RESULT,
                hciEventInfo.javaClass
            )
            if (showMethod == null) {
                pendingForegroundResults.remove(req.cardId)
                return false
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
        val ctx = appContext ?: return false
        val hciEventInfo = buildSyntheticHciEventInfo(classLoader, ctx, listener, req) ?: return false
        val cardInfo = resolveSyntheticCardInfo(classLoader, ctx, listener, req.cardId)
        if (cardInfo != null) {
            val balanceFen = req.currentBalanceFen ?: listener.getBalanceOverlay(req.cardId)?.balanceFen
            if (balanceFen != null) {
                ReflectUtils.setField(cardInfo, "mCardBalance", clampIntFen(balanceFen))
            }
        }

        val islandAvailable = isIslandSimpleSwipeAvailable(classLoader, ctx)
        if (islandAvailable && cardInfo != null) {
            if (invokeSimpleSwipeNotification(classLoader, ctx, cardInfo, hciEventInfo)) {
                return true
            }
        }

        if (launchDoubleClickActivityWithResult(ctx, req.cardId, hciEventInfo)) {
            return true
        }

        if (cardInfo != null) {
            return invokeSimpleSwipeNotification(classLoader, ctx, cardInfo, hciEventInfo)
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

    private fun hookSimpleSwipeNotification(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val utilClass = classLoader.loadClass(CLASS_SIMPLE_SWIPE_UTIL)
            val cardInfoClass = classLoader.loadClass(CLASS_CARD_INFO)
            val hciClass = classLoader.loadClass(CLASS_HCI_EVENT_INFO)

            // m(Context, CardInfo, HciEventInfo) -> title
            val titleMethod = findMethod(
                utilClass,
                "m",
                Context::class.java,
                cardInfoClass,
                hciClass
            )
            if (titleMethod != null) {
                module.hook(titleMethod).intercept { chain ->
                    val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                    val cardInfo = chain.getArg(1) ?: return@intercept chain.proceed()
                    val hciEventInfo = chain.getArg(2) ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    if (!listener.isVirtualCard(aid)) {
                        return@intercept chain.proceed()
                    }
                    buildSimpleSwipeTitle(ctx, hciEventInfo, aid!!)
                }
            }

            // l(Context, CardInfo, HciEventInfo) -> subtitle
            val subtitleMethod = findMethod(
                utilClass,
                "l",
                Context::class.java,
                cardInfoClass,
                hciClass
            )
            if (subtitleMethod != null) {
                module.hook(subtitleMethod).intercept { chain ->
                    val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                    val cardInfo = chain.getArg(1) ?: return@intercept chain.proceed()
                    val hciEventInfo = chain.getArg(2) ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    if (!listener.isVirtualCard(aid)) {
                        return@intercept chain.proceed()
                    }
                    buildSimpleSwipeSubtitle(ctx, cardInfo, hciEventInfo, aid!!, listener)
                }
            }

            // d(Context, CardInfo, HciEventInfo, Icon) -> RemoteViews
            val rvMethod = findMethod(
                utilClass,
                "d",
                Context::class.java,
                cardInfoClass,
                hciClass,
                Icon::class.java
            )
            if (rvMethod != null) {
                module.hook(rvMethod).intercept { chain ->
                    val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                    val cardInfo = chain.getArg(1) ?: return@intercept chain.proceed()
                    val hciEventInfo = chain.getArg(2) ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    if (!listener.isVirtualCard(aid)) {
                        return@intercept chain.proceed()
                    }
                    val rv = chain.proceed() as? RemoteViews ?: return@intercept null
                    val success = invokeHciIsSuccess(hciEventInfo)
                    val btnRightId = resId(ctx, "btn_right", "id")
                    val ivRightIconId = resId(ctx, "iv_right_icon", "id")
                    val drawableName = if (success) {
                        "simple_card_swiping_successed"
                    } else {
                        "simple_card_swiping_failed"
                    }
                    val drawableId = resId(ctx, drawableName, "drawable")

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
        val success = meta?.success ?: invokeHciIsSuccess(hciEventInfo)
        val customMsg = meta?.message?.takeIf { it.isNotBlank() }
            ?: invokeHciGetDescription(hciEventInfo)?.takeIf { it.isNotBlank() }

        if (success) {
            return getStringOrFallback(
                ctx,
                "simple_card_swiping_status_success",
                defaultTransactionStatus(ctx, true)
            )
        }
        if (customMsg != null) {
            return customMsg
        }
        return getStringOrFallback(
            ctx,
            "simple_card_swiping_status_failure",
            defaultTransactionStatus(ctx, false)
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
        val success = meta?.success ?: invokeHciIsSuccess(hciEventInfo)
        val hasAmount = meta?.hasAmount == true
        val amountFen = meta?.amountFen ?: 0L
        val customMsg = meta?.message?.takeIf { it.isNotBlank() }
        val overlay = listener.getBalanceOverlay(aid)
        val cardName = (ReflectUtils.getField(cardInfo, "mCardName") as? String).orEmpty()

        val parts = ArrayList<String>(3)
        if (success && hasAmount && overlay != null) {
            val contentId = resId(ctx, "simple_card_swiping_status_content", "string")
            if (contentId != 0) {
                parts.add(ctx.getString(contentId, formatYuan(amountFen), formatYuan(overlay.balanceFen)))
            } else {
                parts.add("¥${formatYuan(amountFen)}")
                parts.add(formatSimpleSwipeBalance(ctx, overlay.balanceFen))
            }
        } else {
            if (hasAmount) {
                parts.add("¥${formatYuan(amountFen)}")
            }
            if (overlay != null) {
                parts.add(formatSimpleSwipeBalance(ctx, overlay.balanceFen))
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
        return getStringOrFallback(ctx, "simple_card_swiping_status_card_swiped", "")
    }

    private fun buildSyntheticHciEventInfo(
        classLoader: ClassLoader,
        ctx: Context?,
        listener: WalletEventListener,
        req: TransactionResultData
    ): Any? {
        return try {
            val hciClass = classLoader.loadClass(CLASS_HCI_EVENT_INFO)
            val typeEnumClass = classLoader.loadClass("$CLASS_HCI_EVENT_INFO\$b")
            val nonTxEnum = typeEnumClass.enumConstants
                ?.firstOrNull { (it as Enum<*>).name == "NonTransaction" }
                ?: return null

            val ctor = hciClass.getDeclaredConstructor(String::class.java, typeEnumClass)
                .apply { isAccessible = true }
            val instance = ctor.newInstance(req.cardId, nonTxEnum)

            setFieldAny(instance, listOf("b", "f11318b", "f11110b"), System.currentTimeMillis())
            setFieldAny(
                instance,
                listOf("c", "f11319c", "f11111c"),
                if (req.hasAmount) clampIntFen(req.amountFen) else 0
            )
            val balanceFen = req.currentBalanceFen ?: listener.getBalanceOverlay(req.cardId)?.balanceFen
            if (balanceFen != null) {
                setFieldAny(instance, listOf("d", "f11320d", "f11112d"), clampIntFen(balanceFen))
            }

            findMethod(hciClass, "C", java.lang.Boolean.TYPE)?.invoke(instance, req.success)
            val statusText = req.message.ifBlank {
                if (ctx != null) defaultTransactionStatus(ctx, req.success) else ""
            }
            findMethod(hciClass, "l", String::class.java)?.invoke(instance, statusText)

            val extra = Bundle().apply {
                putBoolean(KIT_EXTRA_SYNTHETIC_TX, true)
                putBoolean(KIT_EXTRA_SUCCESS, req.success)
                putBoolean(KIT_EXTRA_HAS_AMOUNT, req.hasAmount)
                putLong(KIT_EXTRA_AMOUNT_FEN, req.amountFen)
                putString(KIT_EXTRA_MESSAGE, req.message)
            }
            findMethod(hciClass, "z", Bundle::class.java)?.invoke(instance, extra)
            instance
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "TsmKit: failed to construct HciEventInfo", t)
            null
        }
    }

    private fun extractKitMetaFromHci(hciEventInfo: Any, aid: String): TransactionResultData? {
        val bundle = try {
            findMethod(hciEventInfo.javaClass, "c")?.invoke(hciEventInfo) as? Bundle
        } catch (_: Throwable) {
            null
        } ?: return null
        if (!bundle.getBoolean(KIT_EXTRA_SYNTHETIC_TX, false)) {
            return null
        }
        return TransactionResultData(
            cardId = aid,
            success = bundle.getBoolean(KIT_EXTRA_SUCCESS, invokeHciIsSuccess(hciEventInfo)),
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
        return HyperOs3SyntheticCardFactory.create(module, classLoader, descriptor)
    }

    private fun isIslandSimpleSwipeAvailable(classLoader: ClassLoader, ctx: Context): Boolean {
        return try {
            val cls = classLoader.loadClass(CLASS_ISLAND_MANAGER)
            val method = cls.getDeclaredMethod("a", Context::class.java).apply { isAccessible = true }
            (method.invoke(null, ctx) as? Boolean) == true
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to query IslandManager", t)
            false
        }
    }

    private fun invokeSimpleSwipeNotification(
        classLoader: ClassLoader,
        ctx: Context,
        cardInfo: Any,
        hciEventInfo: Any
    ): Boolean {
        return try {
            val utilClass = classLoader.loadClass(CLASS_SIMPLE_SWIPE_UTIL)
            val cardInfoClass = classLoader.loadClass(CLASS_CARD_INFO)
            val hciClass = classLoader.loadClass(CLASS_HCI_EVENT_INFO)
            val method = utilClass.getDeclaredMethod(
                "e",
                Context::class.java,
                cardInfoClass,
                hciClass
            ).apply { isAccessible = true }
            method.invoke(null, ctx, cardInfo, hciEventInfo)
            true
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to invoke SimpleSwipe notification", t)
            false
        }
    }

    private fun applyBalanceBlur(ctx: Context, container: View) {
        val classLoader = hostClassLoader ?: return
        try {
            val blurClass = classLoader.loadClass(CLASS_BLUR_MANAGER)
            val getInstance = blurClass.getDeclaredMethod(METHOD_BLUR_GET_INSTANCE)
                .apply { isAccessible = true }
            val instance = getInstance.invoke(null) ?: return
            val apply = blurClass.getDeclaredMethod(
                METHOD_BLUR_APPLY,
                Context::class.java,
                View::class.java
            ).apply { isAccessible = true }
            apply.invoke(instance, ctx, container)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to apply balance blur", t)
        }
    }

    private fun invokeFadeInView(fragment: Any, view: View) {
        try {
            findMethod(fragment.javaClass, METHOD_FADE_IN_VIEW, View::class.java)?.invoke(fragment, view)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to invoke fade-in animation", t)
        }
    }

    private fun invokeIsFlipTinyScreen(fragment: Any): Boolean {
        return try {
            (findMethod(fragment.javaClass, METHOD_IS_FLIP_TINY_SCREEN)?.invoke(fragment) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isCardStackPoppedUp(cardStack: Any): Boolean {
        return try {
            (findMethod(cardStack.javaClass, "I")?.invoke(cardStack) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun invokeCardStackBottomY(cardStack: Any): Float? {
        return try {
            findMethod(cardStack.javaClass, "getTopCardContentBottomY")?.invoke(cardStack) as? Float
        } catch (_: Throwable) {
            null
        }
    }

    private fun isFragmentViewReady(fragment: Any): Boolean {
        val added = (invokeNoArg(fragment, "isAdded") as? Boolean) == true
        val view = invokeNoArg(fragment, "getView") as? View
        val activity = invokeNoArg(fragment, "getActivity") as? Activity
        return added && view != null && activity != null && !activity.isFinishing && !activity.isDestroyed
    }

    private fun isFragmentForegroundActive(fragment: Any): Boolean {
        if (!isFragmentViewReady(fragment)) return false
        return (invokeNoArg(fragment, "isResumed") as? Boolean) == true
    }

    private fun stackListContainsAid(fragment: Any, targetAid: String): Boolean {
        val stackList = getFieldAny(fragment, FIELDS_STACK_LIST) as? List<*> ?: return false
        for (item in stackList) {
            val cardInfo = extractCardInfo(item) ?: continue
            val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
            if (aid == targetAid) return true
        }
        return false
    }

    private fun extractCardInfo(stackItem: Any?): Any? {
        if (stackItem == null) return null
        return try {
            findMethod(stackItem.javaClass, "a")?.invoke(stackItem)
        } catch (_: Throwable) {
            null
        } ?: getFieldAny(stackItem, FIELDS_STACK_ITEM_CARD)
    }

    private fun resolveOuterFragment(listener: Any, fragmentClass: Class<*>): Any? {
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

    private fun resolveFragmentContext(fragment: Any?): Context? {
        if (fragment == null) return appContext
        (invokeNoArg(fragment, "getContext") as? Context)?.let { return it }
        (invokeNoArg(fragment, "getActivity") as? Context)?.let { return it }
        (getFieldAny(fragment, FIELDS_FRAGMENT_APP_CONTEXT) as? Context)?.let { return it }
        return appContext
    }

    private fun captureContext(ctx: Context, listener: WalletEventListener) {
        val applicationContext = ctx.applicationContext ?: ctx
        appContext = applicationContext
        listener.onWalletContextReady(applicationContext)
    }

    private fun invokeHciGetAid(hciEventInfo: Any?): String? {
        if (hciEventInfo == null) return null
        return try {
            findMethod(hciEventInfo.javaClass, "e")?.invoke(hciEventInfo) as? String
        } catch (_: Throwable) {
            null
        } ?: (getFieldAny(hciEventInfo, listOf("a", "f11317a", "f11109a")) as? String)
    }

    private fun invokeHciIsSuccess(hciEventInfo: Any?): Boolean {
        if (hciEventInfo == null) return false
        return try {
            (findMethod(hciEventInfo.javaClass, "i")?.invoke(hciEventInfo) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun invokeHciGetDescription(hciEventInfo: Any?): String? {
        if (hciEventInfo == null) return null
        return try {
            findMethod(hciEventInfo.javaClass, "b")?.invoke(hciEventInfo) as? String
        } catch (_: Throwable) {
            null
        }
    }

    private fun formatBalanceReminder(ctx: Context, balanceFen: Long): String {
        val res = resId(ctx, "trans_card_balance_reminder_content", "string")
        if (res != 0) {
            try {
                return ctx.getString(res, balanceFen / 100.0)
            } catch (_: Throwable) {
            }
        }
        return String.format(Locale.US, "¥%.2f", balanceFen / 100.0)
    }

    private fun formatSimpleSwipeBalance(ctx: Context, balanceFen: Long): String {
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

    private fun defaultTransactionStatus(ctx: Context, success: Boolean): String {
        val name = if (success) "transaction_status_success" else "transaction_status_failure"
        val fallback = if (success) "Success" else "Failed"
        return getStringOrFallback(ctx, name, fallback)
    }

    private fun getStringOrFallback(ctx: Context, name: String, fallback: String): String {
        val id = resId(ctx, name, "string")
        if (id == 0) return fallback
        return try {
            ctx.getString(id)
        } catch (_: Throwable) {
            fallback
        }
    }

    private fun getDimension(ctx: Context, name: String): Float {
        val id = resId(ctx, name, "dimen")
        if (id == 0) return 0f
        return try {
            ctx.resources.getDimension(id)
        } catch (_: Throwable) {
            0f
        }
    }

    private fun resId(ctx: Context, name: String, defType: String): Int {
        return try {
            ctx.resources.getIdentifier(name, defType, ctx.packageName)
        } catch (_: Throwable) {
            0
        }
    }

    private fun formatYuan(fen: Long): String = String.format(Locale.US, "%.2f", fen / 100.0)

    private fun clampIntFen(fen: Long): Int =
        fen.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

    private fun invokeNoArg(target: Any, methodName: String): Any? {
        return try {
            findMethod(target.javaClass, methodName)?.invoke(target)
        } catch (_: Throwable) {
            null
        }
    }

    private fun findMethod(cls: Class<*>, name: String, vararg params: Class<*>): Method? {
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

    private fun findField(cls: Class<*>, names: List<String>): Field? {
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

    private fun getFieldAny(target: Any?, names: List<String>): Any? {
        if (target == null) return null
        val field = findField(target.javaClass, names) ?: return null
        return try {
            field.get(target)
        } catch (_: Throwable) {
            null
        }
    }

    private fun getBooleanFieldAny(target: Any?, names: List<String>): Boolean {
        return (getFieldAny(target, names) as? Boolean) == true
    }

    private fun setFieldAny(target: Any, names: List<String>, value: Any?): Boolean {
        val field = findField(target.javaClass, names) ?: return false
        return try {
            field.set(target, value)
            true
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        // HyperOS 3 SwitchCardFragment & Kit UI symbols
        private const val CLASS_SWITCH_CARD_FRAGMENT = "k7.n0"
        private const val METHOD_ON_VIEW_CREATED = "b2"
        private const val FIELD_ACTIVE_STACK_ITEM = "H0"
        private const val FIELD_CARD_STACK_VIEW = "X"
        private val FIELDS_STACK_LIST = listOf("d1", "f22157d1")
        private const val FIELD_TOP_SLIDE_VIEW = "G0"
        private val FIELDS_SHOWING_RESULT = listOf("q1", "f22182q1")
        private val FIELDS_PAYING_FLAG = listOf("a1", "f22154a1")
        private val FIELDS_BALANCE_CONTAINER = listOf("i0", "f22165i0")
        private val FIELDS_BALANCE_TEXT_LAYOUT = listOf("k0", "f22169k0")
        private val FIELDS_BALANCE_TEXT = listOf("l0", "f22171l0")
        private val FIELDS_BALANCE_TIPS = listOf("j0", "f22167j0")
        private val FIELDS_POST_PAID_LAYOUT = listOf("r0", "f22183r0")
        private val FIELDS_RECHARGE_BUTTON = listOf("q0", "f22181q0")
        private const val METHOD_UPDATE_BALANCE = "n7"
        private const val METHOD_TOGGLE_FLIP_UI = "v9"
        private const val METHOD_IS_FLIP_TINY_SCREEN = "k3"
        private const val CLASS_BLUR_MANAGER = "k7.g"
        private const val METHOD_BLUR_GET_INSTANCE = "h"
        private const val METHOD_BLUR_APPLY = "o"
        private const val METHOD_FADE_IN_VIEW = "U8"
        private const val METHOD_REPOSITION_FINGER_LAYER = "N8"
        private const val FIELD_SWIPE_RESOURCES_VIEW = "V0"
        private const val METHOD_REPOSITION_SWIPE_RESOURCES = "F8"
        private const val METHOD_SHOW_HCI_RESULT = "q8"
        private const val CLASS_RECHARGE_CLICK_LISTENER = "k7.n0\$h"
        private const val CLASS_SIMPLE_SWIPE_UTIL = "com.miui.tsmclient.util.f3"
        private const val CLASS_ISLAND_MANAGER = "f5.j"
        private const val CLASS_UPLOAD_HCI_EVENT_WORKER = "com.miui.tsmclient.worker.UploadHciEventWorker"
        private const val METHOD_UPLOAD_HCI_EVENT = "t"
        private val FIELDS_FRAGMENT_APP_CONTEXT = listOf("i", "f11676i")
        private val FIELDS_STACK_ITEM_CARD = listOf("a", "f14164a")

        private const val CLASS_HCI_EVENT_INFO = "com.miui.tsmclient.hcievent.HciEventInfo"
        private const val CLASS_CARD_INFO = "com.miui.tsmclient.entity.CardInfo"

        private const val KIT_EXTRA_SYNTHETIC_TX = "kit_synthetic_tx"
        private const val KIT_EXTRA_SUCCESS = "kit_success"
        private const val KIT_EXTRA_HAS_AMOUNT = "kit_has_amount"
        private const val KIT_EXTRA_AMOUNT_FEN = "kit_amount_fen"
        private const val KIT_EXTRA_MESSAGE = "kit_message"
    }
}
