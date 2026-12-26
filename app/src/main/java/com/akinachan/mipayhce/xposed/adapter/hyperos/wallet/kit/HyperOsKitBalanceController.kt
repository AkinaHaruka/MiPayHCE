package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet.kit

import android.content.Context
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.HyperOsSymbols
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.BalanceOverlayData
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule

internal class HyperOsKitBalanceController(
    private val module: XposedModule,
    private val symbols: HyperOsSymbols,
    private val reflect: HyperOsKitReflectHelper,
    private val appContextProvider: () -> Context?,
    private val hostClassLoaderProvider: () -> ClassLoader?,
    private val activeFragmentProvider: () -> Any?
) {
    fun install(classLoader: ClassLoader, listener: WalletEventListener) {
        hookBalanceRendering(classLoader, listener)
        hookRechargeButtonClick(classLoader, listener)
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

        // Mirror overlay balance into matching CardInfo items in the stack list
        val stackList = reflect.getFieldAny(fragment, symbols.stackListFields) as? List<*>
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
        if (reflect.getBooleanFieldAny(fragment, symbols.showingResultFields)) return
        if (reflect.getBooleanFieldAny(fragment, symbols.payingFlagFields)) return

        val cardStack = ReflectUtils.getField(fragment, symbols.cardStackViewField) ?: return
        if (reflect.isCardStackPoppedUp(cardStack)) return

        val activeStackItem = ReflectUtils.getField(fragment, symbols.activeStackItemField) ?: return
        val activeCardInfo = reflect.extractCardInfo(activeStackItem) ?: return
        val activeAid = ReflectUtils.getField(activeCardInfo, "mAid") as? String ?: return
        if (!listener.isVirtualCard(activeAid)) return
        if (changedCardId != null && changedCardId != activeAid) return

        val container = reflect.getFieldAny(fragment, symbols.balanceContainerFields) as? View ?: return
        val overlay = overlayLookup(activeAid)
        val wasVisible = container.visibility == View.VISIBLE
        val shouldBeVisible = overlay != null

        if (wasVisible && shouldBeVisible) {
            // In-place update without re-triggering fade animation
            ReflectUtils.setField(activeCardInfo, "mCardBalance", reflect.clampIntFen(overlay!!.balanceFen))
            val ctx = reflect.resolveFragmentContext(fragment, appContextProvider()) ?: container.context
            (reflect.getFieldAny(fragment, symbols.balanceTextFields) as? TextView)?.text =
                reflect.formatBalanceReminder(ctx, overlay.balanceFen)
            val isTiny = reflect.invokeIsFlipTinyScreen(fragment)
            (reflect.getFieldAny(fragment, symbols.rechargeButtonFields) as? Button)?.visibility =
                if (overlay.showRechargeButton && !isTiny) View.VISIBLE else View.GONE
        } else if (wasVisible != shouldBeVisible) {
            try {
                reflect.findMethod(fragment.javaClass, symbols.updateBalanceMethod, java.lang.Boolean.TYPE)
                    ?.invoke(fragment, true)
                reflect.findMethod(fragment.javaClass, symbols.repositionFingerLayerMethod)
                    ?.invoke(fragment)
                val swipeResView = ReflectUtils.getField(fragment, symbols.swipeResourcesViewField) as? View
                if (swipeResView != null && swipeResView.visibility == View.VISIBLE) {
                    reflect.findMethod(fragment.javaClass, symbols.repositionSwipeResourcesMethod, View::class.java)
                        ?.invoke(fragment, swipeResView)
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: live balance layout refresh failed", t)
            }
        }
    }

    private fun hookBalanceRendering(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val fragmentClass = classLoader.loadClass(symbols.switchCardFragmentClass)

            val updateBalance = reflect.findMethod(
                fragmentClass,
                symbols.updateBalanceMethod,
                java.lang.Boolean.TYPE
            )
            if (updateBalance != null) {
                module.hook(updateBalance).intercept { chain ->
                    val show = (chain.getArg(0) as? Boolean) == true
                    if (!show) {
                        return@intercept chain.proceed()
                    }
                    val fragment = chain.thisObject ?: return@intercept chain.proceed()
                    val stackItem = ReflectUtils.getField(fragment, symbols.activeStackItemField)
                        ?: return@intercept chain.proceed()
                    val cardStack = ReflectUtils.getField(fragment, symbols.cardStackViewField)
                        ?: return@intercept chain.proceed()
                    if (reflect.isCardStackPoppedUp(cardStack)) {
                        return@intercept chain.proceed()
                    }
                    val cardInfo = reflect.extractCardInfo(stackItem) ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    if (aid == null || !listener.isVirtualCard(aid)) {
                        return@intercept chain.proceed()
                    }

                    val container = reflect.getFieldAny(fragment, symbols.balanceContainerFields) as? View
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
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "TsmKit: missing ${symbols.switchCardFragmentClass}.${symbols.updateBalanceMethod}(boolean)"
                )
            }

            val toggleFlipUi = reflect.findMethod(fragmentClass, symbols.toggleFlipUiMethod)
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

        applyBalanceBlur(ctx, container)

        (reflect.getFieldAny(fragment, symbols.balanceTextLayoutFields) as? View)?.visibility = View.VISIBLE
        (reflect.getFieldAny(fragment, symbols.postPaidLayoutFields) as? View)?.visibility = View.GONE
        (reflect.getFieldAny(fragment, symbols.balanceTipsFields) as? View)?.visibility = View.GONE

        val balanceText = reflect.getFieldAny(fragment, symbols.balanceTextFields) as? TextView
        balanceText?.text = reflect.formatBalanceReminder(ctx, overlay.balanceFen)

        val rechargeButton = reflect.getFieldAny(fragment, symbols.rechargeButtonFields) as? Button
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
        val stackItem = ReflectUtils.getField(fragment, symbols.activeStackItemField) ?: return
        val cardInfo = reflect.extractCardInfo(stackItem) ?: return
        val aid = ReflectUtils.getField(cardInfo, "mAid") as? String ?: return
        if (!listener.isVirtualCard(aid)) return

        val rechargeButton = reflect.getFieldAny(fragment, symbols.rechargeButtonFields) as? Button ?: return
        val overlay = listener.getBalanceOverlay(aid)
        val isTiny = reflect.invokeIsFlipTinyScreen(fragment)
        rechargeButton.visibility = if (overlay != null && overlay.showRechargeButton && !isTiny) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun hookRechargeButtonClick(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val fragmentClass = classLoader.loadClass(symbols.switchCardFragmentClass)
            val listenerClass = classLoader.loadClass(symbols.rechargeClickListenerClass)
            val onValidClick = reflect.findMethod(listenerClass, "b", View::class.java) ?: return

            module.hook(onValidClick).intercept { chain ->
                val clickListener = chain.thisObject ?: return@intercept chain.proceed()
                val fragment = reflect.resolveOuterFragment(clickListener, fragmentClass)
                    ?: return@intercept chain.proceed()
                val stackItem = ReflectUtils.getField(fragment, symbols.activeStackItemField)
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

    private fun applyBalanceBlur(ctx: Context, container: View) {
        val classLoader = hostClassLoaderProvider() ?: return
        try {
            val blurClass = classLoader.loadClass(symbols.blurManagerClass)
            val getInstance = blurClass.getDeclaredMethod(symbols.blurManagerGetInstanceMethod)
                .apply { isAccessible = true }
            val instance = getInstance.invoke(null) ?: return
            val apply = blurClass.getDeclaredMethod(
                symbols.blurManagerApplyMethod,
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
            reflect.findMethod(fragment.javaClass, symbols.fadeInViewMethod, View::class.java)
                ?.invoke(fragment, view)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to invoke fade-in animation", t)
        }
    }
}
