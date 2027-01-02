package com.akinachan.mipayhce.xposed.core.nfc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.core.kit.nfc.KitRuntimeHub
import com.akinachan.mipayhce.xposed.core.nfc.forward.HceApduForwarder
import com.akinachan.mipayhce.xposed.core.nfc.state.ActiveHceTarget
import com.akinachan.mipayhce.xposed.core.nfc.state.NfcTargetStateManager
import com.akinachan.mipayhce.xposed.core.nfc.wake.EnhanceHceWakeHelper
import com.akinachan.mipayhce.xposed.core.port.NfcEventListener
import com.akinachan.mipayhce.xposed.core.port.NfcInjectionPort
import com.akinachan.mipayhce.xposed.core.port.RoutingAction
import com.akinachan.mipayhce.xposed.core.port.SystemAdapter
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

class NfcFeatureController(
    private val module: XposedModule,
    private val adapter: SystemAdapter,
    private val nfcPort: NfcInjectionPort
) : NfcEventListener {

    @Volatile
    private var nfcContext: Context? = null

    @Volatile
    private var forwarder: HceApduForwarder? = null

    @Volatile
    private var sessionIntercepted: Boolean = false

    @Volatile
    private var activeRfTarget: ActiveHceTarget? = null

    @Volatile
    private var lastCeT4tWildcardPreselect: Boolean? = null

    private val receiverRegistered = AtomicBoolean(false)
    private val wakeHelper = EnhanceHceWakeHelper(module)

    private val deferredHandler = Handler(Looper.getMainLooper())
    private val pendingActionLock = Any()

    @Volatile
    private var pendingPostSessionAction: (() -> Unit)? = null

    private val pendingSessionTimeoutRunnable = Runnable {
        flushPendingRoutingAction("rf_session_timeout")
    }

    private lateinit var kitRuntimeHub: KitRuntimeHub

    private val stateManager: NfcTargetStateManager = NfcTargetStateManager(
        module = module,
        isSystemWalletSelected = { nfcPort.isSystemWalletSelected() },
        onApplyTarget = { target, reason ->
            syncCeT4tWildcardPreselect(true)
            executeOrDeferRoutingAction(reason) {
                val effectiveTarget = stateManager.currentValidTarget() ?: target
                resetSession()
                nfcPort.reapplyRouting(RoutingAction.APPLY_TARGET, reason)
                preBindTarget(effectiveTarget)
            }
        },
        onRestoreDefault = { reason ->
            syncCeT4tWildcardPreselect(false)
            executeOrDeferRoutingAction("restore:$reason") {
                resetSession()
                nfcPort.reapplyRouting(RoutingAction.RESTORE_DEFAULT, "restore:$reason")
            }
        },
        onSuspendToNativeWallet = { reason ->
            syncCeT4tWildcardPreselect(false)
            cancelPendingAndResetSession()
            nfcPort.resetRadioIdentity(reason)
        },
        onEffectiveTargetChanged = { prev, next ->
            syncCeT4tWildcardPreselect(next != null)
            if (prev != null) {
                kitRuntimeHub.onCardDeselected(prev.syntheticAid, prev.serviceKey)
            }
            if (next != null) {
                kitRuntimeHub.onCardSelected(next.syntheticAid, next.serviceKey)
            }
        }
    )

    init {
        kitRuntimeHub = KitRuntimeHub(
            module = module,
            allowedWalletPackages = adapter.walletPackages,
            currentTargetProvider = { stateManager.currentValidTarget() }
        )
    }

    private val activeHceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            when (intent.action) {
                SharedConstants.ACTION_SET_ACTIVE_HCE -> stateManager.onBroadcastReceived(intent)
                SharedConstants.ACTION_WAKE_ENHANCE_HCE -> wakeHelper.onWakeBroadcastReceived(context ?: nfcContext, intent)
                SharedConstants.ACTION_REGISTER_TSM_KIT_BRIDGE -> kitRuntimeHub.onWalletBridgeBroadcastReceived(context ?: nfcContext, intent)
            }
        }
    }

    fun install(classLoader: ClassLoader) {
        nfcPort.install(classLoader, this)
    }

    override fun onNfcServiceReady(context: Context) {
        nfcContext = context
        kitRuntimeHub.attachContext(context)
        registerReceiverIfNeeded(context)
    }

    override fun getActiveTarget(): ActiveHceTarget? = stateManager.currentValidTarget()

    override fun onSystemWalletChanged(isSystemWalletSelected: Boolean) {
        stateManager.onSystemWalletChanged(isSystemWalletSelected)
    }

    override fun onRfSessionActivated() {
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
            kitRuntimeHub.onCardActived(target.syntheticAid, target.serviceKey)
            try {
                ensureForwarder(target).prepareBind()
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to prepare bind on RF activation", t)
            }
            if (defaultOnly) {
                try {
                    nfcPort.onDefaultCardRfActivated(target)
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "onDefaultCardRfActivated failed", t)
                }
            }
        } else {
            sessionIntercepted = false
            activeRfTarget = null
        }
    }

    override fun onApduReceived(apdu: ByteArray): Boolean {
        val target = stateManager.currentValidTarget() ?: return false
        sessionIntercepted = true
        module.log(Log.INFO, MiPayHceModule.TAG, "HCE APDU -> ${target.cardName}, len=${apdu.size}")
        try {
            ensureForwarder(target).forwardApdu(apdu)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to forward APDU to ${target.cardName}", t)
            return false
        }
        val prevRfTarget = activeRfTarget
        if (prevRfTarget == null) {
            activeRfTarget = target
            kitRuntimeHub.onCardActived(target.syntheticAid, target.serviceKey)
        } else if (prevRfTarget.syntheticAid != target.syntheticAid) {
            activeRfTarget = target
            kitRuntimeHub.onCardDeactived(prevRfTarget.syntheticAid, prevRfTarget.serviceKey)
            kitRuntimeHub.onCardActived(target.syntheticAid, target.serviceKey)
        }
        kitRuntimeHub.onPhoneReceivedApdu(target.syntheticAid, target.serviceKey, apdu)
        return true
    }

    override fun onRfSessionDeactivated() {
        if (sessionIntercepted) {
            module.log(Log.INFO, MiPayHceModule.TAG, "HCE deactivated")
            forwarder?.onDeactivated()
            val rfTarget = activeRfTarget
            activeRfTarget = null
            sessionIntercepted = false
            if (rfTarget != null) {
                kitRuntimeHub.onCardDeactived(rfTarget.syntheticAid, rfTarget.serviceKey)
            }
        }
        flushPendingRoutingAction("rf_deactivated")
    }

    private fun registerReceiverIfNeeded(context: Context) {
        if (!receiverRegistered.compareAndSet(false, true)) return
        try {
            val filter = IntentFilter().apply {
                addAction(SharedConstants.ACTION_SET_ACTIVE_HCE)
                addAction(SharedConstants.ACTION_WAKE_ENHANCE_HCE)
                addAction(SharedConstants.ACTION_REGISTER_TSM_KIT_BRIDGE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(activeHceReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(activeHceReceiver, filter)
            }
        } catch (t: Throwable) {
            receiverRegistered.set(false)
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to register receiver", t)
        }
    }

    private fun executeOrDeferRoutingAction(reason: String, action: () -> Unit) {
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

    private fun flushPendingRoutingAction(trigger: String) {
        deferredHandler.removeCallbacks(pendingSessionTimeoutRunnable)
        val action = synchronized(pendingActionLock) {
            pendingPostSessionAction.also { pendingPostSessionAction = null }
        } ?: return
        module.log(Log.INFO, MiPayHceModule.TAG, "Flushing deferred routing update ($trigger)")
        action()
    }

    private fun resetSession() {
        val wasIntercepted = sessionIntercepted
        val rfTarget = activeRfTarget
        sessionIntercepted = false
        activeRfTarget = null
        if (wasIntercepted && rfTarget != null) {
            kitRuntimeHub.onCardDeactived(rfTarget.syntheticAid, rfTarget.serviceKey)
        }
        forwarder?.unbind()
        forwarder = null
    }

    private fun cancelPendingAndResetSession() {
        deferredHandler.removeCallbacks(pendingSessionTimeoutRunnable)
        synchronized(pendingActionLock) {
            pendingPostSessionAction = null
        }
        resetSession()
    }

    private fun syncCeT4tWildcardPreselect(enabled: Boolean) {
        if (lastCeT4tWildcardPreselect == enabled) return
        val rc = try {
            nfcPort.setCeT4tWildcardPreselect(enabled)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to update CE_T4T wildcard preselect ($enabled)", t)
            return
        }
        if (rc == 0) {
            lastCeT4tWildcardPreselect = enabled
            module.log(Log.INFO, MiPayHceModule.TAG, "CE_T4T wildcard preselect -> $enabled (rc=0)")
        } else {
            module.log(Log.WARN, MiPayHceModule.TAG, "CE_T4T wildcard preselect -> $enabled failed (rc=$rc)")
        }
    }

    private fun preBindTarget(target: ActiveHceTarget) {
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
        val ctx = nfcContext ?: throw IllegalStateException("NFC service context not yet captured")
        return HceApduForwarder(
            module = module,
            context = ctx,
            target = target,
            onResponse = nfcPort::sendApduResponse,
            onApduResponseSent = { response ->
                kitRuntimeHub.onPhoneSentApdu(target.syntheticAid, target.serviceKey, response)
            }
        ).also { forwarder = it }
    }

    companion object {
        private const val RF_SESSION_DEFER_TIMEOUT_MS = 5_000L
    }
}
