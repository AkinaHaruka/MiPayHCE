package com.akinachan.mipayhce.xposed.common.nfc.hook

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.kit.nfc.KitRuntimeHub
import com.akinachan.mipayhce.xposed.common.nfc.forward.HceApduForwarder
import com.akinachan.mipayhce.xposed.common.nfc.state.ActiveHceTarget
import com.akinachan.mipayhce.xposed.common.nfc.state.NfcTargetStateManager
import io.github.libxposed.api.XposedModule

internal class HostEmulationHook(
    private val module: XposedModule,
    private val contextProvider: () -> Context?,
    private val stateManager: NfcTargetStateManager,
    private val sendResponseToNfcc: (ByteArray) -> Unit,
    private val kitHub: KitRuntimeHub? = null
) {
    @Volatile
    private var forwarder: HceApduForwarder? = null

    @Volatile
    private var sessionIntercepted: Boolean = false

    @Volatile
    private var activeRfTarget: ActiveHceTarget? = null

    @Volatile
    private var lastRfOnSentMs: Long = 0L

    private val deferredHandler = Handler(Looper.getMainLooper())
    private val pendingActionLock = Any()

    @Volatile
    private var pendingPostSessionAction: (() -> Unit)? = null

    private val pendingSessionTimeoutRunnable = Runnable {
        flushPendingRoutingAction("rf_session_timeout")
    }

    fun install(classLoader: ClassLoader) {
        try {
            val hemClass = classLoader.loadClass("com.android.nfc.cardemulation.HostEmulationManager")

            hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationActivated" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val target = stateManager.currentValidTarget()
                    if (target != null) {
                        sessionIntercepted = true
                        activeRfTarget = target
                        val defaultOnly = stateManager.isDefaultOnlyActive()
                        module.log(
                            Log.INFO,
                            MiPayHceModule.TAG,
                            "HCE activated -> ${target.cardName} (defaultOnly=$defaultOnly)"
                        )
                        kitHub?.onCardActived(target.syntheticAid, target.serviceKey)
                        ensureForwarder(target).prepareBind()
                        if (defaultOnly) {
                            triggerTsmRfOnEvent()
                        }
                    } else {
                        sessionIntercepted = false
                        activeRfTarget = null
                    }
                    chain.proceed()
                }
            }

            hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationData" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == ByteArray::class.java
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val target = stateManager.currentValidTarget() ?: return@intercept chain.proceed()
                    val apdu = chain.getArg(0) as? ByteArray ?: return@intercept chain.proceed()
                    sessionIntercepted = true
                    module.log(Log.INFO, MiPayHceModule.TAG, "HCE APDU -> ${target.cardName}, len=${apdu.size}")
                    ensureForwarder(target).forwardApdu(apdu)
                    val prevRfTarget = activeRfTarget
                    if (prevRfTarget == null) {
                        activeRfTarget = target
                        kitHub?.onCardActived(target.syntheticAid, target.serviceKey)
                    } else if (prevRfTarget.syntheticAid != target.syntheticAid) {
                        activeRfTarget = target
                        kitHub?.onCardDeactived(prevRfTarget.syntheticAid, prevRfTarget.serviceKey)
                        kitHub?.onCardActived(target.syntheticAid, target.serviceKey)
                    }
                    kitHub?.onPhoneReceivedApdu(target.syntheticAid, target.serviceKey, apdu)
                    null
                }
            }

            hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationDeactivated" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (sessionIntercepted) {
                        module.log(Log.INFO, MiPayHceModule.TAG, "HCE deactivated")
                        forwarder?.onDeactivated()
                        val rfTarget = activeRfTarget
                        activeRfTarget = null
                        sessionIntercepted = false
                        if (rfTarget != null) {
                            kitHub?.onCardDeactived(rfTarget.syntheticAid, rfTarget.serviceKey)
                        }
                    }
                    flushPendingRoutingAction("rf_deactivated")
                    chain.proceed()
                }
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed HostEmulationManager hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook HostEmulationManager", t)
        }
    }

    fun executeOrDeferRoutingAction(reason: String, action: () -> Unit) {
        if (sessionIntercepted) {
            synchronized(pendingActionLock) {
                pendingPostSessionAction = action
            }
            deferredHandler.removeCallbacks(pendingSessionTimeoutRunnable)
            deferredHandler.postDelayed(pendingSessionTimeoutRunnable, RF_SESSION_DEFER_TIMEOUT_MS)
            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "Deferring routing update ($reason) while RF session is active"
            )
            return
        }
        action()
    }

    fun resetSession() {
        val wasIntercepted = sessionIntercepted
        val rfTarget = activeRfTarget
        sessionIntercepted = false
        activeRfTarget = null
        if (wasIntercepted && rfTarget != null) {
            kitHub?.onCardDeactived(rfTarget.syntheticAid, rfTarget.serviceKey)
        }
        forwarder?.unbind()
        forwarder = null
    }

    fun cancelPendingAndResetSession() {
        deferredHandler.removeCallbacks(pendingSessionTimeoutRunnable)
        synchronized(pendingActionLock) {
            pendingPostSessionAction = null
        }
        resetSession()
    }

    fun preBindTarget(target: ActiveHceTarget) {
        try {
            ensureForwarder(target).prepareBind()
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to pre-bind HCE service", t)
        }
    }

    private fun ensureForwarder(target: ActiveHceTarget): HceApduForwarder {
        val existing = forwarder
        if (existing != null && existing.matches(target)) {
            return existing
        }
        existing?.unbind()
        val ctx = contextProvider() ?: throw IllegalStateException("NfcService context not yet captured")
        return HceApduForwarder(
            module = module,
            context = ctx,
            target = target,
            onResponse = sendResponseToNfcc,
            onApduResponseSent = { response ->
                kitHub?.onPhoneSentApdu(target.syntheticAid, target.serviceKey, response)
            }
        ).also { forwarder = it }
    }

    private fun triggerTsmRfOnEvent() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRfOnSentMs < RF_ON_DEBOUNCE_MS) return
        lastRfOnSentMs = now
        val ctx = contextProvider() ?: return
        try {
            val rfOnIntent = Intent("com.miui.nfc.action.RF_ON").apply {
                setPackage(SharedConstants.PKG_TSM_CLIENT)
                putExtra("event_source", "key_rf_on")
            }
            ctx.startService(rfOnIntent)
            module.log(Log.INFO, MiPayHceModule.TAG, "Triggered TSM RF_ON event for default HCE card")
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to send RF_ON event to TSM client", t)
        }
    }

    private fun flushPendingRoutingAction(trigger: String) {
        deferredHandler.removeCallbacks(pendingSessionTimeoutRunnable)
        val action = synchronized(pendingActionLock) {
            pendingPostSessionAction.also { pendingPostSessionAction = null }
        } ?: return
        module.log(Log.INFO, MiPayHceModule.TAG, "Flushing deferred routing update ($trigger)")
        action()
    }

    companion object {
        private const val RF_ON_DEBOUNCE_MS = 2_000L
        private const val RF_SESSION_DEFER_TIMEOUT_MS = 5_000L
    }
}
