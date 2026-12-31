package com.akinachan.mipayhce.xposed.adapter.miui14.nfc

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.aosp.AospAidRoutingInjector
import com.akinachan.mipayhce.xposed.adapter.aosp.AospHostEmulationInjector
import com.akinachan.mipayhce.xposed.core.nfc.state.ActiveHceTarget
import com.akinachan.mipayhce.xposed.core.port.NfcEventListener
import com.akinachan.mipayhce.xposed.core.port.NfcInjectionPort
import com.akinachan.mipayhce.xposed.core.port.RoutingAction
import io.github.libxposed.api.XposedModule

internal class Miui14NfcInjector(private val module: XposedModule) : NfcInjectionPort {

    @Volatile
    private var eventListener: NfcEventListener? = null

    @Volatile
    private var lastRfOnSentMs: Long = 0L

    private lateinit var serviceHooks: Miui14NfcServiceHooks
    private val tmsChipHooks = Miui14TmsChipHooks(
        module = module,
        isBypassed = { ::serviceHooks.isInitialized && serviceHooks.isWalletSwitchBypassed() }
    )
    private val routingExecutor = Miui14NfcRoutingExecutor(
        module = module,
        tmsChipHooks = tmsChipHooks,
        setCustomUid = ::setCustomUid,
        setCustomAts = ::setCustomAts
    )
    private val aidRoutingInjector = AospAidRoutingInjector(module)
    private val hostEmulationInjector = AospHostEmulationInjector(module)

    init {
        serviceHooks = Miui14NfcServiceHooks(module, routingExecutor)
    }

    override fun install(classLoader: ClassLoader, listener: NfcEventListener) {
        eventListener = listener
        serviceHooks.install(classLoader, listener)
        tmsChipHooks.install(classLoader, listener)
        aidRoutingInjector.install(classLoader, listener)
        hostEmulationInjector.install(classLoader, listener)
    }

    override fun isSystemWalletSelected(): Boolean = serviceHooks.isSystemWalletSelected()

    override fun sendApduResponse(data: ByteArray) = serviceHooks.sendApduResponse(data)

    override fun reapplyRouting(action: RoutingAction, reason: String) {
        routingExecutor.reapplyRouting(
            nfcServiceProvider = { serviceHooks.nfcServiceInstance },
            activeTargetProvider = { eventListener?.getActiveTarget() },
            action = action,
            reason = reason
        )
    }

    override fun resetRadioIdentity(reason: String) {
        routingExecutor.resetRadioIdentity(
            nfcServiceProvider = { serviceHooks.nfcServiceInstance },
            reason = reason
        )
    }

    override fun onDefaultCardRfActivated(target: ActiveHceTarget) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRfOnSentMs < RF_ON_DEBOUNCE_MS) return
        lastRfOnSentMs = now
        val ctx = serviceHooks.nfcContext ?: return
        try {
            val rfOnIntent = Intent(ACTION_RF_ON).apply {
                setPackage(SharedConstants.PKG_TSM_CLIENT)
                putExtra(EXTRA_EVENT_SOURCE, VALUE_KEY_RF_ON)
            }
            ctx.startService(rfOnIntent)
            module.log(Log.INFO, MiPayHceModule.TAG, "Triggered MIUI 14 TSM RF_ON event for default HCE card")
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to send RF_ON event to TSM client", t)
        }
    }

    companion object {
        private const val RF_ON_DEBOUNCE_MS = 2_000L
        private const val ACTION_RF_ON = "com.miui.nfc.action.RF_ON"
        private const val EXTRA_EVENT_SOURCE = "event_source"
        private const val VALUE_KEY_RF_ON = "key_rf_on"
    }
}
