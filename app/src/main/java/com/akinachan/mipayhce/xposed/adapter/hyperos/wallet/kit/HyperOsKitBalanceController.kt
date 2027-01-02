package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet.kit

import android.animation.ObjectAnimator
import android.content.Context
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsWalletSchema
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.BalanceOverlayData
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule

internal class HyperOsKitBalanceController(
    private val module: XposedModule,
    private val reflect: HyperOsKitReflectHelper,
    private val appContextProvider: () -> Context?,
    private val activeFragmentProvider: () -> Any?
) {
    fun install(
        quickSwipe: HyperOsWalletSchema.QuickSwipeSymbols,
        listener: WalletEventListener
    ) {
        hookBalanceRendering(quickSwipe, listener)
        hookRechargeButtonClick(quickSwipe, listener)
    }

    fun updateCardBalanceUi(
        listener: WalletEventListener,
        cardId: String,
        overlay: BalanceOverlayData?
    ) {
        handleBalanceUpdated(
            listener = listener,
            changedCardId = cardId,
            overlayLookup = { aid -> if (aid == cardId) overlay else listener.getBalanceOverlay(aid) }
        )
    }

    fun syncBalanceOverlaysUi(
        listener: WalletEventListener,
        overlays: Map<String, BalanceOverlayData>
    ) {
        handleBalanceUpdated(
            listener = listener,
            changedCardId = null,
            overlayLookup = { aid -> overlays[aid] ?: listener.getBalanceOverlay(aid) }
        )
    }

    private fun handleBalanceUpdated(
        listener: WalletEventListener,
        changedCardId: String?,
        overlayLookup: (String) -> BalanceOverlayData?
    ) {
        val fragment = activeFragmentProvider() ?: return
        val qs = reflect.schema.quickSwipe

        // Mirror overlay balance into matching CardInfo items in the stack list
        val stackList = reflect.getStackList(fragment)
        if (stackList != null) {
            for (item in stackList) {
                val cardInfo = reflect.extractCardInfo(item) ?: continue
                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String ?: continue
                if (!listener.isVirtualCard(aid)) continue
                if (changedCardId != null && changedCardId != aid) continue
                overlayLookup(aid)?.let { overlay ->
                    ReflectUtils.setField(cardInfo, "mCardBalance", reflect.clampIntFen(overlay.balanceFen))
                }
            }
        }

        if (!reflect.isFragmentViewReady(fragment)) return
        if (reflect.isShowingResult(fragment)) return
        if (reflect.isPaying(fragment)) return

        val cardStack = reflect.getCardStackView(fragment) ?: return
        if (reflect.isCardStackPoppedUp(cardStack)) return

        val activeStackItem = reflect.getActiveStackItem(fragment) ?: return
        val activeCardInfo = reflect.extractCardInfo(activeStackItem) ?: return
        val activeAid = ReflectUtils.getField(activeCardInfo, "mAid") as? String ?: return
        if (!listener.isVirtualCard(activeAid)) return
        if (changedCardId != null && changedCardId != activeAid) return

        val container = reflect.findFragmentViewById(fragment, appContextProvider(), ID_BALANCE_CONTAINER)
            ?: return
        val overlay = overlayLookup(activeAid)
        val wasVisible = container.visibility == View.VISIBLE
        val shouldBeVisible = overlay != null

        if (wasVisible && shouldBeVisible) {
            // In-place update without re-triggering fade animation
            ReflectUtils.setField(activeCardInfo, "mCardBalance", reflect.clampIntFen(overlay!!.balanceFen))
            val ctx = reflect.resolveFragmentContext(fragment, appContextProvider()) ?: container.context
            (reflect.findFragmentViewById(fragment, ctx, ID_BALANCE_TEXT) as? TextView)?.text =
                reflect.formatBalanceReminder(ctx, overlay.balanceFen)
            val isTiny = reflect.invokeIsFlipTinyScreen(fragment)
            (reflect.findFragmentViewById(fragment, ctx, ID_RECHARGE_BUTTON) as? Button)?.visibility =
                if (overlay.showRechargeButton && !isTiny) View.VISIBLE else View.GONE
        } else if (wasVisible != shouldBeVisible) {
            try {
                qs.updateBalance?.invoke(fragment, true)
                qs.repositionFingerLayer?.invoke(fragment)
                val swipeResView = reflect.findFragmentViewById(fragment, appContextProvider(), ID_SWIPE_RES_VIEW)
                if (swipeResView != null && swipeResView.visibility == View.VISIBLE) {
                    qs.repositionSwipeResources?.invoke(fragment, swipeResView)
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: live balance layout refresh failed", t)
            }
        }
    }

    private fun hookBalanceRendering(
        quickSwipe: HyperOsWalletSchema.QuickSwipeSymbols,
        listener: WalletEventListener
    ) {
        try {
            val updateBalance = quickSwipe.updateBalance
            if (updateBalance != null) {
                module.hook(updateBalance).intercept { chain ->
                    val show = (chain.getArg(0) as? Boolean) == true
                    if (!show) {
                        return@intercept chain.proceed()
                    }
                    val fragment = chain.thisObject ?: return@intercept chain.proceed()
                    val stackItem = reflect.getActiveStackItem(fragment)
                        ?: return@intercept chain.proceed()
                    val cardStack = reflect.getCardStackView(fragment)
                        ?: return@intercept chain.proceed()
                    if (reflect.isCardStackPoppedUp(cardStack)) {
                        return@intercept chain.proceed()
                    }
                    val cardInfo = reflect.extractCardInfo(stackItem) ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    if (aid == null || !listener.isVirtualCard(aid)) {
                        return@intercept chain.proceed()
                    }

                    val container = reflect.findFragmentViewById(fragment, appContextProvider(), ID_BALANCE_CONTAINER)
                        ?: return@intercept chain.proceed()
                    val overlay = listener.getBalanceOverlay(aid)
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
                module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: SwitchCardFragment updateBalance not resolved")
            }

            val toggleFlipUi = quickSwipe.toggleFlipUi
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
        ReflectUtils.setField(cardInfo, "mCardBalance", reflect.clampIntFen(overlay.balanceFen))

        val wasVisible = container.visibility == View.VISIBLE
        val ctx = reflect.resolveFragmentContext(fragment, appContextProvider()) ?: container.context

        val bottomY = reflect.invokeCardStackBottomY(cardStack)
        if (bottomY != null) {
            container.y = bottomY + reflect.getDimension(ctx, "switch_card_view_margin_bottom")
        }
        container.visibility = View.VISIBLE

        applyBalanceBlur(fragment, ctx, container)

        reflect.findFragmentViewById(fragment, ctx, ID_BALANCE_TEXT_LAYOUT)?.visibility = View.VISIBLE
        reflect.findFragmentViewById(fragment, ctx, ID_POST_PAID_LAYOUT)?.visibility = View.GONE
        reflect.findFragmentViewById(fragment, ctx, ID_BALANCE_TIPS)?.visibility = View.GONE

        val balanceText = reflect.findFragmentViewById(fragment, ctx, ID_BALANCE_TEXT) as? TextView
        balanceText?.text = reflect.formatBalanceReminder(ctx, overlay.balanceFen)

        val rechargeButton = reflect.findFragmentViewById(fragment, ctx, ID_RECHARGE_BUTTON) as? Button
        if (rechargeButton != null) {
            val rechargeResId = reflect.resId(ctx, "recharge", "string")
            if (rechargeResId != 0) {
                rechargeButton.setText(rechargeResId)
            }
            val isTiny = reflect.invokeIsFlipTinyScreen(fragment)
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
        val stackItem = reflect.getActiveStackItem(fragment) ?: return
        val cardInfo = reflect.extractCardInfo(stackItem) ?: return
        val aid = ReflectUtils.getField(cardInfo, "mAid") as? String ?: return
        if (!listener.isVirtualCard(aid)) return

        val rechargeButton = reflect.findFragmentViewById(fragment, appContextProvider(), ID_RECHARGE_BUTTON)
            as? Button ?: return
        val overlay = listener.getBalanceOverlay(aid)
        val isTiny = reflect.invokeIsFlipTinyScreen(fragment)
        rechargeButton.visibility = if (overlay != null && overlay.showRechargeButton && !isTiny) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun hookRechargeButtonClick(
        quickSwipe: HyperOsWalletSchema.QuickSwipeSymbols,
        listener: WalletEventListener
    ) {
        val fragmentClass = quickSwipe.switchCardFragmentClass
        val onValidClick = quickSwipe.rechargeOnValidClick
        if (fragmentClass == null || onValidClick == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: recharge click listener not resolved; skipping")
            return
        }

        try {
            module.hook(onValidClick).intercept { chain ->
                val clickListener = chain.thisObject ?: return@intercept chain.proceed()
                val fragment = reflect.resolveOuterFragment(clickListener, fragmentClass)
                    ?: return@intercept chain.proceed()
                val stackItem = reflect.getActiveStackItem(fragment)
                    ?: return@intercept chain.proceed()
                val cardInfo = reflect.extractCardInfo(stackItem) ?: return@intercept chain.proceed()
                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                if (aid == null || !listener.isVirtualCard(aid)) {
                    return@intercept chain.proceed()
                }

                val ctx = reflect.resolveFragmentContext(fragment, appContextProvider())
                    ?: (chain.getArg(0) as? View)?.context
                    ?: appContextProvider()
                listener.onRechargeButtonClicked(ctx, aid)
                null
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "TsmKit: failed to hook recharge button click", t)
        }
    }

    private fun applyBalanceBlur(fragment: Any, ctx: Context, container: View) {
        val qs = reflect.schema.quickSwipe
        try {
            qs.fragmentApplyBlur?.let {
                it.invoke(fragment, container)
                return
            }
            val getBlur = qs.fragmentGetBlurManager
            val apply = qs.blurManagerApply
            if (getBlur != null && apply != null) {
                val instance = getBlur.invoke(fragment)
                if (instance != null) {
                    apply.invoke(instance, ctx, container)
                    return
                }
            }
            val getInstance = qs.blurManagerGetInstance
            if (getInstance != null && apply != null) {
                val instance = getInstance.invoke(null)
                if (instance != null) {
                    apply.invoke(instance, ctx, container)
                    return
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to apply balance blur", t)
        }
    }

    private fun invokeFadeInView(fragment: Any, view: View) {
        val fadeInMethod = reflect.schema.quickSwipe.fadeInView
        if (fadeInMethod != null) {
            try {
                fadeInMethod.invoke(fragment, view)
                return
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: native fadeInView failed, using alpha fallback", t)
            }
        }
        try {
            view.alpha = 0f
            ObjectAnimator.ofFloat(view, View.ALPHA, 0f, 1f).apply {
                startDelay = 300L
                duration = 400L
                start()
            }
        } catch (_: Throwable) {
            view.alpha = 1f
        }
    }

    companion object {
        private const val ID_BALANCE_CONTAINER = "layout_balance_reminder"
        private const val ID_BALANCE_TEXT_LAYOUT = "balance_text_layout"
        private const val ID_BALANCE_TEXT = "balance_text"
        private const val ID_BALANCE_TIPS = "layout_balance_reminder_tips"
        private const val ID_POST_PAID_LAYOUT = "post_paid_card_layout"
        private const val ID_RECHARGE_BUTTON = "btn_balance_reminder_recharge"
        private const val ID_SWIPE_RES_VIEW = "swipe_card_res_view"
    }
}
