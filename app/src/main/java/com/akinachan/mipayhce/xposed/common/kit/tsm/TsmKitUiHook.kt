package com.akinachan.mipayhce.xposed.common.kit.tsm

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
import com.akinachan.mipayhce.xposed.common.tsm.store.TsmCardStore
import com.akinachan.mipayhce.xposed.common.tsm.store.TsmSyntheticCardFactory
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal class TsmKitUiHook(
    private val module: XposedModule,
    private val cardStore: TsmCardStore,
    private val overlayStore: TsmKitOverlayStore,
    private val bridgeClient: TsmKitBridgeClient,
    private val spec: TsmKitHookSpec
) {
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var hostClassLoader: ClassLoader? = null

    @Volatile
    private var activeFragmentRef: WeakReference<Any>? = null

    private val pendingForegroundResults = ConcurrentHashMap<String, TransactionResultRequest>()

    fun install(classLoader: ClassLoader) {
        hostClassLoader = classLoader
        bridgeClient.onBalanceUpdated = { cardId -> handleBalanceUpdated(cardId) }
        bridgeClient.onTransactionResult = { request -> handleTransactionResult(request) }

        hookContextCapture(classLoader)
        hookSwitchCardFragmentLifecycle(classLoader)
        hookBalanceRendering(classLoader)
        hookRechargeButtonClick(classLoader)
        hookUploadHciEventGuard(classLoader)
        hookShowHciResult(classLoader)
        hookSimpleSwipeNotification(classLoader)
    }

    private fun hookContextCapture(classLoader: ClassLoader) {
        try {
            val appOnCreate = Application::class.java.getDeclaredMethod("onCreate")
            module.hook(appOnCreate).intercept { chain ->
                val result = chain.proceed()
                val app = chain.thisObject as? Application
                if (app != null) {
                    captureContext(app)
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
                    captureContext(ctx)
                }
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to hook CardInfoManager.getAll context capture", t)
        }
    }

    private fun hookSwitchCardFragmentLifecycle(classLoader: ClassLoader) {
        try {
            val fragmentClass = classLoader.loadClass(spec.switchCardFragmentClass)

            val onViewCreated = findMethod(
                fragmentClass,
                spec.onViewCreatedMethod,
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
                            captureContext(ctx)
                        }
                    }
                    result
                }
            } else {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "TsmKit: missing ${spec.switchCardFragmentClass}.${spec.onViewCreatedMethod}(View, Bundle)"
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

    private fun hookBalanceRendering(classLoader: ClassLoader) {
        try {
            val fragmentClass = classLoader.loadClass(spec.switchCardFragmentClass)

            val updateBalance = findMethod(fragmentClass, spec.updateBalanceMethod, java.lang.Boolean.TYPE)
            if (updateBalance != null) {
                module.hook(updateBalance).intercept { chain ->
                    val show = (chain.getArg(0) as? Boolean) == true
                    if (!show) {
                        return@intercept chain.proceed()
                    }
                    val fragment = chain.thisObject ?: return@intercept chain.proceed()
                    val stackItem = ReflectUtils.getField(fragment, spec.activeStackItemField)
                        ?: return@intercept chain.proceed()
                    val cardStack = ReflectUtils.getField(fragment, spec.cardStackViewField)
                        ?: return@intercept chain.proceed()
                    if (isCardStackPoppedUp(cardStack)) {
                        return@intercept chain.proceed()
                    }
                    val cardInfo = extractCardInfo(stackItem) ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    if (!SharedConstants.isSyntheticAid(aid)) {
                        return@intercept chain.proceed()
                    }

                    val container = getFieldAny(fragment, spec.balanceContainerFields) as? View
                        ?: return@intercept chain.proceed()
                    val overlay = overlayStore.get(aid)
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
                    "TsmKit: missing ${spec.switchCardFragmentClass}.${spec.updateBalanceMethod}(boolean)"
                )
            }

            val toggleFlipUi = findMethod(fragmentClass, spec.toggleFlipUiMethod)
            if (toggleFlipUi != null) {
                module.hook(toggleFlipUi).intercept { chain ->
                    val result = chain.proceed()
                    val fragment = chain.thisObject ?: return@intercept result
                    enforceSyntheticRechargeVisibility(fragment)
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
        overlay: CardBalanceOverlay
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

        (getFieldAny(fragment, spec.balanceTextLayoutFields) as? View)?.visibility = View.VISIBLE
        (getFieldAny(fragment, spec.postPaidLayoutFields) as? View)?.visibility = View.GONE
        (getFieldAny(fragment, spec.balanceTipsFields) as? View)?.visibility = View.GONE

        val balanceText = getFieldAny(fragment, spec.balanceTextFields) as? TextView
        balanceText?.text = formatBalanceReminder(ctx, overlay.balanceFen)

        val rechargeButton = getFieldAny(fragment, spec.rechargeButtonFields) as? Button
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

    private fun enforceSyntheticRechargeVisibility(fragment: Any) {
        val stackItem = ReflectUtils.getField(fragment, spec.activeStackItemField) ?: return
        val cardInfo = extractCardInfo(stackItem) ?: return
        val aid = ReflectUtils.getField(cardInfo, "mAid") as? String ?: return
        if (!SharedConstants.isSyntheticAid(aid)) return

        val rechargeButton = getFieldAny(fragment, spec.rechargeButtonFields) as? Button ?: return
        val overlay = overlayStore.get(aid)
        val isTiny = invokeIsFlipTinyScreen(fragment)
        rechargeButton.visibility = if (overlay != null && overlay.showRechargeButton && !isTiny) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun handleBalanceUpdated(changedCardId: String?) {
        val fragment = activeFragmentRef?.get() ?: return

        // Mirror overlay balance into matching CardInfo items in the stack list
        val stackList = getFieldAny(fragment, spec.stackListFields) as? List<*>
        if (stackList != null) {
            for (item in stackList) {
                val cardInfo = extractCardInfo(item) ?: continue
                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String ?: continue
                if (!SharedConstants.isSyntheticAid(aid)) continue
                if (changedCardId != null && changedCardId != aid) continue
                overlayStore.get(aid)?.let { overlay ->
                    ReflectUtils.setField(cardInfo, "mCardBalance", clampIntFen(overlay.balanceFen))
                }
            }
        }

        if (!isFragmentViewReady(fragment)) return
        if (getBooleanFieldAny(fragment, spec.showingResultFields)) return
        if (getBooleanFieldAny(fragment, spec.payingFlagFields)) return

        val cardStack = ReflectUtils.getField(fragment, spec.cardStackViewField) ?: return
        if (isCardStackPoppedUp(cardStack)) return

        val activeStackItem = ReflectUtils.getField(fragment, spec.activeStackItemField) ?: return
        val activeCardInfo = extractCardInfo(activeStackItem) ?: return
        val activeAid = ReflectUtils.getField(activeCardInfo, "mAid") as? String ?: return
        if (!SharedConstants.isSyntheticAid(activeAid)) return
        if (changedCardId != null && changedCardId != activeAid) return

        val container = getFieldAny(fragment, spec.balanceContainerFields) as? View ?: return
        val overlay = overlayStore.get(activeAid)
        val wasVisible = container.visibility == View.VISIBLE
        val shouldBeVisible = overlay != null

        if (wasVisible && shouldBeVisible) {
            // In-place update without re-triggering fade animation
            ReflectUtils.setField(activeCardInfo, "mCardBalance", clampIntFen(overlay!!.balanceFen))
            val ctx = resolveFragmentContext(fragment) ?: container.context
            (getFieldAny(fragment, spec.balanceTextFields) as? TextView)?.text =
                formatBalanceReminder(ctx, overlay.balanceFen)
            val isTiny = invokeIsFlipTinyScreen(fragment)
            (getFieldAny(fragment, spec.rechargeButtonFields) as? Button)?.visibility =
                if (overlay.showRechargeButton && !isTiny) View.VISIBLE else View.GONE
        } else if (wasVisible != shouldBeVisible) {
            try {
                findMethod(fragment.javaClass, spec.updateBalanceMethod, java.lang.Boolean.TYPE)
                    ?.invoke(fragment, true)
                findMethod(fragment.javaClass, spec.repositionFingerLayerMethod)
                    ?.invoke(fragment)
                val swipeResView = ReflectUtils.getField(fragment, spec.swipeResourcesViewField) as? View
                if (swipeResView != null && swipeResView.visibility == View.VISIBLE) {
                    findMethod(fragment.javaClass, spec.repositionSwipeResourcesMethod, View::class.java)
                        ?.invoke(fragment, swipeResView)
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: live balance layout refresh failed", t)
            }
        }
    }

    private fun hookRechargeButtonClick(classLoader: ClassLoader) {
        try {
            val fragmentClass = classLoader.loadClass(spec.switchCardFragmentClass)
            val listenerClass = classLoader.loadClass(spec.rechargeClickListenerClass)
            val onValidClick = findMethod(listenerClass, "b", View::class.java) ?: return

            module.hook(onValidClick).intercept { chain ->
                val listener = chain.thisObject ?: return@intercept chain.proceed()
                val fragment = resolveOuterFragment(listener, fragmentClass)
                    ?: return@intercept chain.proceed()
                val stackItem = ReflectUtils.getField(fragment, spec.activeStackItemField)
                    ?: return@intercept chain.proceed()
                val cardInfo = extractCardInfo(stackItem) ?: return@intercept chain.proceed()
                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                if (!SharedConstants.isSyntheticAid(aid)) {
                    return@intercept chain.proceed()
                }

                val ctx = resolveFragmentContext(fragment)
                    ?: (chain.getArg(0) as? View)?.context
                    ?: appContext
                bridgeClient.notifyChargeButtonPressed(ctx, aid!!)
                null
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "TsmKit: failed to hook recharge button click", t)
        }
    }

    private fun hookUploadHciEventGuard(classLoader: ClassLoader) {
        try {
            val workerClass = classLoader.loadClass(spec.uploadHciEventWorkerClass)
            val hciClass = classLoader.loadClass(CLASS_HCI_EVENT_INFO)
            val cardInfoClass = classLoader.loadClass(CLASS_CARD_INFO)
            val uploadMethod = workerClass.getDeclaredMethod(
                spec.uploadHciEventMethod,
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
                if (SharedConstants.isSyntheticAid(cardAid) || SharedConstants.isSyntheticAid(hciAid)) {
                    return@intercept null
                }
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to hook UploadHciEventWorker guard", t)
        }
    }

    private fun hookShowHciResult(classLoader: ClassLoader) {
        try {
            val fragmentClass = classLoader.loadClass(spec.switchCardFragmentClass)
            val hciClass = classLoader.loadClass(CLASS_HCI_EVENT_INFO)
            val showMethod = findMethod(fragmentClass, spec.showHciResultMethod, hciClass) ?: return

            module.hook(showMethod).intercept { chain ->
                val result = chain.proceed()
                val fragment = chain.thisObject ?: return@intercept result
                val hciEventInfo = chain.getArg(0) ?: return@intercept result
                val aid = invokeHciGetAid(hciEventInfo)
                if (!SharedConstants.isSyntheticAid(aid)) {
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

    private fun applyForegroundResultDecorations(fragment: Any, req: TransactionResultRequest) {
        try {
            val topSlideView = ReflectUtils.getField(fragment, spec.topSlideViewField) as? View ?: return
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

    private fun handleTransactionResult(req: TransactionResultRequest) {
        val classLoader = hostClassLoader ?: return
        val fragment = activeFragmentRef?.get()
        if (fragment != null &&
            isFragmentForegroundActive(fragment) &&
            stackListContainsAid(fragment, req.cardId)
        ) {
            val ctx = resolveFragmentContext(fragment) ?: appContext
            val hciEventInfo = buildSyntheticHciEventInfo(classLoader, ctx, req) ?: return
            if (showInForeground(fragment, req, hciEventInfo)) {
                return
            }
        }

        showInBackground(classLoader, req)
    }

    private fun showInForeground(fragment: Any, req: TransactionResultRequest, hciEventInfo: Any): Boolean {
        return try {
            pendingForegroundResults[req.cardId] = req
            val topSlideView = ReflectUtils.getField(fragment, spec.topSlideViewField)
            if (topSlideView != null) {
                try {
                    findMethod(topSlideView.javaClass, "b")?.invoke(topSlideView)
                } catch (_: Throwable) {
                }
            }
            val showMethod = findMethod(
                fragment.javaClass,
                spec.showHciResultMethod,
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

    private fun showInBackground(classLoader: ClassLoader, req: TransactionResultRequest) {
        val ctx = appContext ?: return
        val hciEventInfo = buildSyntheticHciEventInfo(classLoader, ctx, req) ?: return
        val cardInfo = resolveSyntheticCardInfo(classLoader, ctx, req.cardId)
        if (cardInfo != null) {
            overlayStore.get(req.cardId)?.let { overlay ->
                ReflectUtils.setField(cardInfo, "mCardBalance", clampIntFen(overlay.balanceFen))
            }
        }

        val islandAvailable = isIslandSimpleSwipeAvailable(classLoader, ctx)
        if (islandAvailable && cardInfo != null) {
            if (invokeSimpleSwipeNotification(classLoader, ctx, cardInfo, hciEventInfo)) {
                return
            }
        }

        if (launchDoubleClickActivityWithResult(ctx, req.cardId, hciEventInfo)) {
            return
        }

        if (cardInfo != null) {
            invokeSimpleSwipeNotification(classLoader, ctx, cardInfo, hciEventInfo)
        }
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

    private fun hookSimpleSwipeNotification(classLoader: ClassLoader) {
        try {
            val utilClass = classLoader.loadClass(spec.simpleSwipeUtilClass)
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
                    if (!SharedConstants.isSyntheticAid(aid)) {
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
                    if (!SharedConstants.isSyntheticAid(aid)) {
                        return@intercept chain.proceed()
                    }
                    buildSimpleSwipeSubtitle(ctx, cardInfo, hciEventInfo, aid!!)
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
                    if (!SharedConstants.isSyntheticAid(aid)) {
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
        aid: String
    ): String {
        val meta = extractKitMetaFromHci(hciEventInfo, aid)
        val success = meta?.success ?: invokeHciIsSuccess(hciEventInfo)
        val hasAmount = meta?.hasAmount == true
        val amountFen = meta?.amountFen ?: 0L
        val customMsg = meta?.message?.takeIf { it.isNotBlank() }
        val overlay = overlayStore.get(aid)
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
        req: TransactionResultRequest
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
            overlayStore.get(req.cardId)?.let { overlay ->
                setFieldAny(instance, listOf("d", "f11320d", "f11112d"), clampIntFen(overlay.balanceFen))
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

    private fun extractKitMetaFromHci(hciEventInfo: Any, aid: String): TransactionResultRequest? {
        val bundle = try {
            findMethod(hciEventInfo.javaClass, "c")?.invoke(hciEventInfo) as? Bundle
        } catch (_: Throwable) {
            null
        } ?: return null
        if (!bundle.getBoolean(KIT_EXTRA_SYNTHETIC_TX, false)) {
            return null
        }
        return TransactionResultRequest(
            cardId = aid,
            success = bundle.getBoolean(KIT_EXTRA_SUCCESS, invokeHciIsSuccess(hciEventInfo)),
            hasAmount = bundle.getBoolean(KIT_EXTRA_HAS_AMOUNT, false),
            amountFen = bundle.getLong(KIT_EXTRA_AMOUNT_FEN, 0L),
            message = bundle.getString(KIT_EXTRA_MESSAGE).orEmpty()
        )
    }

    private fun resolveSyntheticCardInfo(classLoader: ClassLoader, ctx: Context, cardId: String): Any? {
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
        cardStore.reloadCards()
        cardStore.reloadEnhancedServices()
        cardStore.findCardByAid(cardId)?.let { card ->
            return TsmSyntheticCardFactory.createForStandard(module, ctx, classLoader, card, cardStore)
        }
        cardStore.findEnhancedCardByAid(cardId)?.let { resolved ->
            return TsmSyntheticCardFactory.createForEnhanced(module, classLoader, resolved, cardStore)
        }
        return null
    }

    private fun isIslandSimpleSwipeAvailable(classLoader: ClassLoader, ctx: Context): Boolean {
        return try {
            val cls = classLoader.loadClass(spec.islandManagerClass)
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
            val utilClass = classLoader.loadClass(spec.simpleSwipeUtilClass)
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
            val blurClass = classLoader.loadClass(spec.blurManagerClass)
            val getInstance = blurClass.getDeclaredMethod(spec.blurManagerGetInstanceMethod)
                .apply { isAccessible = true }
            val instance = getInstance.invoke(null) ?: return
            val apply = blurClass.getDeclaredMethod(
                spec.blurManagerApplyMethod,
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
            findMethod(fragment.javaClass, spec.fadeInViewMethod, View::class.java)?.invoke(fragment, view)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to invoke fade-in animation", t)
        }
    }

    private fun invokeIsFlipTinyScreen(fragment: Any): Boolean {
        return try {
            (findMethod(fragment.javaClass, spec.isFlipTinyScreenMethod)?.invoke(fragment) as? Boolean) == true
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
        val stackList = getFieldAny(fragment, spec.stackListFields) as? List<*> ?: return false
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
        } ?: getFieldAny(stackItem, spec.stackItemCardFields)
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
        (getFieldAny(fragment, spec.fragmentAppContextFields) as? Context)?.let { return it }
        return appContext
    }

    private fun captureContext(ctx: Context) {
        val applicationContext = ctx.applicationContext ?: ctx
        appContext = applicationContext
        bridgeClient.ensureRegistered(applicationContext)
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
        private const val CLASS_HCI_EVENT_INFO = "com.miui.tsmclient.hcievent.HciEventInfo"
        private const val CLASS_CARD_INFO = "com.miui.tsmclient.entity.CardInfo"

        private const val KIT_EXTRA_SYNTHETIC_TX = "kit_synthetic_tx"
        private const val KIT_EXTRA_SUCCESS = "kit_success"
        private const val KIT_EXTRA_HAS_AMOUNT = "kit_has_amount"
        private const val KIT_EXTRA_AMOUNT_FEN = "kit_amount_fen"
        private const val KIT_EXTRA_MESSAGE = "kit_message"
    }
}
