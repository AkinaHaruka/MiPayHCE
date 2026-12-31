package com.akinachan.mipayhce.xposed.adapter.miui14.wallet.kit

import android.animation.ObjectAnimator
import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.miui14.resolve.Miui14OptionalBlurSymbols
import com.akinachan.mipayhce.xposed.adapter.miui14.resolve.Miui14SwitchCardSymbols
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.ui.Miui14SwitchCardBridge
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import com.akinachan.mipayhce.xposed.core.port.BalanceOverlayData
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference

/**
 * Controls the MIUI 14 quick-swipe balance reminder bar for virtual HCE cards using pure
 * Android resource ID lookups (`rootView.findViewById(res.getIdentifier(...))`), native
 * `ObjectAnimator` alpha fade-in, and dynamic recharge click wrapping.
 */
internal class Miui14KitBalanceController(
    private val module: XposedModule,
    private val switchCardSymbols: Miui14SwitchCardSymbols,
    private val optionalBlur: Miui14OptionalBlurSymbols?,
    private val bridge: Miui14SwitchCardBridge,
    private val appContextProvider: () -> Context?,
    private val activeFragmentProvider: () -> Any?
) {
    @Volatile
    private var lastRechargeClickMs: Long = 0L

    fun install(listener: WalletEventListener) {
        hookBalanceRendering(listener)
    }

    fun attachRechargeButtonInterceptor(
        fragment: Any,
        rootView: View?,
        listener: WalletEventListener
    ) {
        val rechargeButton = bridge.findViewByResName(rootView, ID_RECHARGE_BUTTON) as? Button ?: return
        val existingListener = extractOnClickListener(rechargeButton)
        if (existingListener is RechargeClickInterceptor) {
            return
        }
        if (existingListener == null) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "MIUI 14 TsmKit: original recharge OnClickListener unavailable; skipping wrap to preserve native behavior"
            )
            return
        }
        rechargeButton.setOnClickListener(
            RechargeClickInterceptor(
                fragmentRef = WeakReference(fragment),
                delegate = existingListener,
                listener = listener
            )
        )
    }

    private inner class RechargeClickInterceptor(
        private val fragmentRef: WeakReference<Any>,
        private val delegate: View.OnClickListener,
        private val listener: WalletEventListener
    ) : View.OnClickListener {
        override fun onClick(clickedView: View) {
            val currentFragment = fragmentRef.get()
            val cardInfo = bridge.getActiveCardInfo(currentFragment)
            val aid = cardInfo?.let { ReflectUtils.getField(it, "mAid") as? String }
            if (aid != null && listener.isVirtualCard(aid)) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastRechargeClickMs < RECHARGE_CLICK_DEBOUNCE_MS) {
                    return
                }
                lastRechargeClickMs = now
                val ctx = bridge.resolveFragmentContext(currentFragment, appContextProvider())
                    ?: clickedView.context
                    ?: appContextProvider()
                listener.onRechargeButtonClicked(ctx, aid)
                return
            }
            delegate.onClick(clickedView)
        }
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

        val stackList = bridge.getStackList(fragment)
        if (stackList != null) {
            for (item in stackList) {
                val cardInfo = bridge.extractCardInfo(item) ?: continue
                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String ?: continue
                if (!listener.isVirtualCard(aid)) continue
                if (changedCardId != null && changedCardId != aid) continue
                overlayLookup(aid)?.let { overlay ->
                    ReflectUtils.setField(cardInfo, "mCardBalance", bridge.clampIntFen(overlay.balanceFen))
                }
            }
        }

        if (!bridge.isFragmentViewReady(fragment)) return
        if (bridge.isShowingResult(fragment)) return

        val cardStack = bridge.getCardStack(fragment) ?: return
        if (bridge.isCardStackPoppedUp(cardStack)) return

        val activeCardInfo = bridge.getActiveCardInfo(fragment) ?: return
        val activeAid = ReflectUtils.getField(activeCardInfo, "mAid") as? String ?: return
        if (!listener.isVirtualCard(activeAid)) return
        if (changedCardId != null && changedCardId != activeAid) return

        val rootView = bridge.getRootView(fragment) ?: return
        val container = bridge.findViewByResName(rootView, ID_BALANCE_CONTAINER) ?: return
        val overlay = overlayLookup(activeAid)
        val wasVisible = container.visibility == View.VISIBLE
        val shouldBeVisible = overlay != null

        if (wasVisible && shouldBeVisible) {
            ReflectUtils.setField(activeCardInfo, "mCardBalance", bridge.clampIntFen(overlay!!.balanceFen))
            val ctx = bridge.resolveFragmentContext(fragment, appContextProvider()) ?: container.context
            (bridge.findViewByResName(rootView, ID_BALANCE_TEXT) as? TextView)?.text =
                bridge.formatBalanceReminder(ctx, overlay.balanceFen)
            val isTiny = bridge.isFlipTinyScreen(fragment)
            (bridge.findViewByResName(rootView, ID_RECHARGE_BUTTON) as? Button)?.visibility =
                if (overlay.showRechargeButton && !isTiny) View.VISIBLE else View.GONE
        } else if (wasVisible != shouldBeVisible) {
            try {
                switchCardSymbols.updateBalance?.invoke(fragment, true)
                switchCardSymbols.repositionFingerLayer?.invoke(fragment)
                val swipeResView = bridge.findViewByResName(rootView, ID_SWIPE_CARD_RES_VIEW)
                if (swipeResView != null && swipeResView.visibility == View.VISIBLE) {
                    switchCardSymbols.repositionSwipeResources?.invoke(fragment, swipeResView)
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: live balance layout refresh failed", t)
            }
        }
    }

    private fun hookBalanceRendering(listener: WalletEventListener) {
        val updateBalance = switchCardSymbols.updateBalance
        if (updateBalance != null) {
            try {
                module.hook(updateBalance).intercept { chain ->
                    val show = (chain.getArg(0) as? Boolean) == true
                    if (!show) {
                        return@intercept chain.proceed()
                    }
                    val fragment = chain.thisObject ?: return@intercept chain.proceed()
                    val cardStack = bridge.getCardStack(fragment) ?: return@intercept chain.proceed()
                    if (bridge.isCardStackPoppedUp(cardStack)) {
                        return@intercept chain.proceed()
                    }
                    val cardInfo = bridge.getActiveCardInfo(fragment) ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    if (aid == null || !listener.isVirtualCard(aid)) {
                        return@intercept chain.proceed()
                    }

                    val rootView = bridge.getRootView(fragment) ?: return@intercept chain.proceed()
                    val container = bridge.findViewByResName(rootView, ID_BALANCE_CONTAINER)
                        ?: return@intercept chain.proceed()
                    val overlay = listener.getBalanceOverlay(aid)
                    if (overlay == null) {
                        container.clearAnimation()
                        container.visibility = View.INVISIBLE
                        return@intercept null
                    }

                    renderBalanceOverlay(
                        fragment = fragment,
                        rootView = rootView,
                        cardStack = cardStack,
                        cardInfo = cardInfo,
                        container = container,
                        overlay = overlay
                    )
                    null
                }
                module.log(Log.INFO, MiPayHceModule.TAG, "Installed MIUI 14 balance rendering hook (${updateBalance.name})")
            } catch (t: Throwable) {
                module.log(Log.ERROR, MiPayHceModule.TAG, "MIUI 14 TsmKit: failed to hook balance rendering", t)
            }
        } else {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: updateBalance method not resolved")
        }

        switchCardSymbols.toggleFlipUi?.let { toggleFlipUi ->
            try {
                module.hook(toggleFlipUi).intercept { chain ->
                    val result = chain.proceed()
                    val fragment = chain.thisObject ?: return@intercept result
                    enforceSyntheticRechargeVisibility(fragment, listener)
                    result
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: failed to hook toggleFlipUi", t)
            }
        }
    }

    private fun renderBalanceOverlay(
        fragment: Any,
        rootView: View,
        cardStack: Any,
        cardInfo: Any,
        container: View,
        overlay: BalanceOverlayData
    ) {
        ReflectUtils.setField(cardInfo, "mCardBalance", bridge.clampIntFen(overlay.balanceFen))

        val wasVisible = container.visibility == View.VISIBLE
        val ctx = bridge.resolveFragmentContext(fragment, appContextProvider()) ?: container.context

        val bottomY = bridge.getCardStackBottomY(cardStack)
        if (bottomY != null) {
            container.y = bottomY + bridge.getDimension(ctx, "switch_card_view_margin_bottom")
        }
        container.visibility = View.VISIBLE

        applyOptionalBlur(ctx, container)

        bridge.findViewByResName(rootView, ID_BALANCE_TEXT_LAYOUT)?.visibility = View.VISIBLE
        bridge.findViewByResName(rootView, ID_POST_PAID_LAYOUT)?.visibility = View.GONE
        bridge.findViewByResName(rootView, ID_BALANCE_TIPS)?.visibility = View.GONE

        (bridge.findViewByResName(rootView, ID_BALANCE_TEXT) as? TextView)?.text =
            bridge.formatBalanceReminder(ctx, overlay.balanceFen)

        val rechargeButton = bridge.findViewByResName(rootView, ID_RECHARGE_BUTTON) as? Button
        if (rechargeButton != null) {
            val rechargeResId = bridge.resId(ctx, "recharge", "string")
            if (rechargeResId != 0) {
                rechargeButton.setText(rechargeResId)
            }
            val isTiny = bridge.isFlipTinyScreen(fragment)
            rechargeButton.visibility = if (overlay.showRechargeButton && !isTiny) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }

        if (!wasVisible) {
            container.alpha = 0f
            ObjectAnimator.ofFloat(container, View.ALPHA, 0f, 1f).apply {
                duration = FADE_IN_DURATION_MS
                start()
            }
        }
    }

    private fun enforceSyntheticRechargeVisibility(fragment: Any, listener: WalletEventListener) {
        val cardInfo = bridge.getActiveCardInfo(fragment) ?: return
        val aid = ReflectUtils.getField(cardInfo, "mAid") as? String ?: return
        if (!listener.isVirtualCard(aid)) return

        val rootView = bridge.getRootView(fragment) ?: return
        val rechargeButton = bridge.findViewByResName(rootView, ID_RECHARGE_BUTTON) as? Button ?: return
        val overlay = listener.getBalanceOverlay(aid)
        val isTiny = bridge.isFlipTinyScreen(fragment)
        rechargeButton.visibility = if (overlay != null && overlay.showRechargeButton && !isTiny) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun applyOptionalBlur(ctx: Context, container: View) {
        val blur = optionalBlur ?: return
        try {
            val instance = blur.getInstance.invoke(null) ?: return
            blur.applyBlur.invoke(instance, ctx, container)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: optional blur failed", t)
        }
    }

    private fun extractOnClickListener(view: View): View.OnClickListener? {
        return try {
            val listenerInfoField = ReflectionMatcher.findFieldByName(View::class.java, "mListenerInfo")
                ?: return null
            val listenerInfo = listenerInfoField.get(view) ?: return null
            val clickListenerField = ReflectionMatcher.findFieldByName(listenerInfo.javaClass, "mOnClickListener")
                ?: return null
            clickListenerField.get(listenerInfo) as? View.OnClickListener
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val FADE_IN_DURATION_MS = 300L
        private const val RECHARGE_CLICK_DEBOUNCE_MS = 500L

        private const val ID_BALANCE_CONTAINER = "layout_balance_reminder"
        private const val ID_BALANCE_TEXT = "balance_text"
        private const val ID_BALANCE_TEXT_LAYOUT = "balance_text_layout"
        private const val ID_BALANCE_TIPS = "layout_balance_reminder_tips"
        private const val ID_POST_PAID_LAYOUT = "post_paid_card_layout"
        private const val ID_RECHARGE_BUTTON = "btn_balance_reminder_recharge"
        private const val ID_SWIPE_CARD_RES_VIEW = "swipe_card_res_view"
    }
}
