package com.akinachan.mipayhce.xposed.common.nfc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.common.kit.nfc.KitRuntimeHub
import com.akinachan.mipayhce.xposed.common.nfc.hook.AidRoutingHook
import com.akinachan.mipayhce.xposed.common.nfc.hook.HostEmulationHook
import com.akinachan.mipayhce.xposed.common.nfc.routing.NfcRoutingController
import com.akinachan.mipayhce.xposed.common.nfc.state.NfcTargetStateManager
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

abstract class BaseNfcServiceHook(protected val module: XposedModule) {

    @Volatile
    private var nfcContext: Context? = null

    @Volatile
    private var nfcServiceInstance: Any? = null

    private var sendDataMethod: Method? = null
    private var getDefaultSeSettingMethod: Method? = null

    @Volatile
    private var walletSwitchBypass: Boolean = false

    private val bypassDefaultSeSpoof = ThreadLocal<Boolean>()
    private val receiverRegistered = AtomicBoolean(false)
    private val routingController = NfcRoutingController(module)
    private val wakeHelper = EnhanceHceWakeHelper(module)

    private lateinit var hostEmulationHook: HostEmulationHook
    private lateinit var kitRuntimeHub: KitRuntimeHub

    private val stateManager: NfcTargetStateManager = NfcTargetStateManager(
        module = module,
        isMiWalletSelected = ::isMiWalletSelected,
        onApplyTarget = { target, reason ->
            hostEmulationHook.executeOrDeferRoutingAction(reason) {
                val effectiveTarget = stateManager.currentValidTarget() ?: target
                hostEmulationHook.resetSession()
                routingController.reapplyNfccRouting(
                    nfcServiceProvider = { nfcServiceInstance },
                    activeTargetProvider = { stateManager.currentValidTarget() },
                    reason = reason
                )
                hostEmulationHook.preBindTarget(effectiveTarget)
            }
        },
        onRestoreEse = { reason ->
            hostEmulationHook.executeOrDeferRoutingAction("restore:$reason") {
                hostEmulationHook.resetSession()
                routingController.reapplyNfccRouting(
                    nfcServiceProvider = { nfcServiceInstance },
                    activeTargetProvider = { stateManager.currentValidTarget() },
                    reason = "restore:$reason"
                )
            }
        },
        onSuspendToNativeWallet = { reason ->
            hostEmulationHook.cancelPendingAndResetSession()
            routingController.resetNativeUidAndAtsIfNeeded(
                nfcServiceProvider = { nfcServiceInstance },
                reason = reason
            )
        },
        onEffectiveTargetChanged = { prev, next ->
            if (prev != null) {
                kitRuntimeHub.onCardDeselected(prev.syntheticAid, prev.serviceKey)
            }
            if (next != null) {
                kitRuntimeHub.onCardSelected(next.syntheticAid, next.serviceKey)
            }
        }
    )

    private val aidRoutingHook = AidRoutingHook(module) { stateManager.currentValidTarget() }

    init {
        kitRuntimeHub = KitRuntimeHub(module) { stateManager.currentValidTarget() }
        hostEmulationHook = HostEmulationHook(
            module = module,
            contextProvider = { nfcContext },
            stateManager = stateManager,
            sendResponseToNfcc = ::sendResponseToNfcc,
            kitHub = kitRuntimeHub
        )
    }

    private val activeHceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            when (intent.action) {
                SharedConstants.ACTION_SET_ACTIVE_HCE -> stateManager.onBroadcastReceived(intent)
                SharedConstants.ACTION_WAKE_ENHANCE_HCE -> wakeHelper.onWakeBroadcastReceived(context ?: nfcContext, intent)
                SharedConstants.ACTION_REGISTER_TSM_KIT_BRIDGE -> kitRuntimeHub.onTsmBridgeBroadcastReceived(context ?: nfcContext, intent)
            }
        }
    }

    fun install(classLoader: ClassLoader) {
        hookNfcService(classLoader)
        aidRoutingHook.install(classLoader)
        hostEmulationHook.install(classLoader)
    }

    protected abstract fun hookSeRoutingBridge(classLoader: ClassLoader, nfcServiceClass: Class<*>)

    /**
     * External callers (e.g. MiNfcAdapter.getSeRouting() from com.miui.tsmclient) must see
     * the real system default wallet setting, otherwise DoubleClickActivity prompts to set
     * Mi Wallet as default. Also observe setSeRouting(int) so switching to HCE Wallet
     * suspends MiPayHCE and restores native Android behavior (routing, UID/ATS, RF_ON).
     */
    protected fun tryHookSeRoutingMethods(
        candidateClass: Class<*>,
        getHooked: Boolean,
        setHooked: Boolean
    ): Pair<Boolean, Boolean> {
        var nextGetHooked = getHooked
        var nextSetHooked = setHooked

        if (!nextGetHooked) {
            candidateClass.declaredMethods.firstOrNull {
                it.name == "getSeRouting" && it.parameterTypes.isEmpty()
            }?.let { getSeRouting ->
                module.hook(getSeRouting).intercept { chain ->
                    bypassDefaultSeSpoof.set(true)
                    try {
                        chain.proceed()
                    } finally {
                        bypassDefaultSeSpoof.remove()
                    }
                }
                nextGetHooked = true
                module.log(Log.INFO, MiPayHceModule.TAG, "Installed getSeRouting() bypass on ${candidateClass.simpleName}")
            }
        }

        if (!nextSetHooked) {
            candidateClass.declaredMethods.firstOrNull {
                it.name == "setSeRouting" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            }?.let { setSeRouting ->
                module.hook(setSeRouting).intercept { chain ->
                    val seId = (chain.getArg(0) as? Int) ?: -1
                    walletSwitchBypass = true
                    val result = try {
                        chain.proceed()
                    } finally {
                        walletSwitchBypass = false
                    }
                    val nowMiWallet = isMiWalletSelected()
                    module.log(
                        Log.INFO,
                        MiPayHceModule.TAG,
                        "System wallet changed: seId=$seId, isMiWallet=$nowMiWallet"
                    )
                    stateManager.onSystemWalletChanged(nowMiWallet)
                    result
                }
                nextSetHooked = true
                module.log(Log.INFO, MiPayHceModule.TAG, "Installed setSeRouting(int) listener on ${candidateClass.simpleName}")
            }
        }

        return nextGetHooked to nextSetHooked
    }

    private fun hookNfcService(classLoader: ClassLoader) {
        try {
            val nfcServiceClass = classLoader.loadClass("com.android.nfc.NfcService")

            sendDataMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "sendData" && m.parameterTypes.size == 1 && m.parameterTypes[0] == ByteArray::class.java
            }?.apply { isAccessible = true }

            routingController.isNfcEnabledMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "isNfcEnabled" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingController.getNciVersionMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "getNciVersion" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingController.computeRoutingParametersMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "computeRoutingParameters" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingController.commitRoutingMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "commitRouting" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingController.applyRoutingExtMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "applyRouting_ext" &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }?.apply { isAccessible = true }

            for (ctor in nfcServiceClass.declaredConstructors) {
                module.hook(ctor).intercept { chain ->
                    val result = chain.proceed()
                    captureNfcService(chain.thisObject, chain.args)
                    result
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "getDefaultSeSetting" && it.parameterTypes.isEmpty()
            }?.let { m ->
                getDefaultSeSettingMethod = m.apply { isAccessible = true }
                module.hook(m).intercept { chain ->
                    if (bypassDefaultSeSpoof.get() != true && stateManager.currentValidTarget() != null) {
                        return@intercept NfcRoutingController.ROUTE_HOST
                    }
                    chain.proceed()
                }
            }

            hookSeRoutingBridge(classLoader, nfcServiceClass)

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "GetDefaultRouteEntry" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (stateManager.currentValidTarget() != null) return@intercept NfcRoutingController.HOST_DEFAULT_ROUTE_ENTRY
                    chain.proceed()
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "getConfiguredDefaultRouteEntry" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (stateManager.currentValidTarget() != null) return@intercept NfcRoutingController.HOST_DEFAULT_ROUTE_ENTRY
                    chain.proceed()
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "computeAndSetRoutingParameters" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (stateManager.currentValidTarget() != null) {
                        routingController.applyHostProtocolAndTechRouting(chain.thisObject)
                        return@intercept null
                    }
                    chain.proceed()
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "computeDiscoveryParameters" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val result = chain.proceed() ?: return@intercept null
                    val screenState = (chain.getArg(0) as? Int) ?: 0
                    if (screenState >= 2 && stateManager.currentValidTarget() != null) {
                        val readerParams = ReflectUtils.getField(chain.thisObject, "mReaderModeParams")
                        if (readerParams == null) {
                            ReflectUtils.setField(result, "mEnableHostRouting", true)
                        }
                    }
                    result
                }
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed NfcService hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook NfcService", t)
        }
    }

    private fun captureNfcService(instance: Any?, args: List<Any?>) {
        if (instance != null) {
            nfcServiceInstance = instance
        }
        val ctx = args.firstOrNull { it is Context } as? Context
            ?: instance?.let { ReflectUtils.getField(it, "mContext") as? Context }
        if (ctx != null) {
            nfcContext = ctx
            kitRuntimeHub.attachContext(ctx)
            registerReceiverIfNeeded(ctx)
        }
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

    private fun sendResponseToNfcc(data: ByteArray) {
        val svc = nfcServiceInstance ?: return
        val method = sendDataMethod ?: return
        try {
            method.invoke(svc, data)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "NfcService.sendData failed", t)
        }
    }

    private fun isMiWalletSelected(): Boolean {
        if (walletSwitchBypass) return false
        val svc = nfcServiceInstance ?: return false
        val method = getDefaultSeSettingMethod ?: return false
        bypassDefaultSeSpoof.set(true)
        return try {
            val realSe = method.invoke(svc) as? Int
            realSe == NfcRoutingController.ROUTE_ESE
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to read real default SE setting", t)
            false
        } finally {
            bypassDefaultSeSpoof.remove()
        }
    }
}
