package com.akinachan.mipayhce.xposed.adapter.hyperos4.nfc

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.model.NfcHexUtils
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.aosp.AospAidRoutingInjector
import com.akinachan.mipayhce.xposed.adapter.aosp.AospHostEmulationInjector
import com.akinachan.mipayhce.xposed.adapter.aosp.AospNfcRoutingConstants
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.nfc.state.ActiveHceTarget
import com.akinachan.mipayhce.xposed.core.port.NfcEventListener
import com.akinachan.mipayhce.xposed.core.port.NfcInjectionPort
import com.akinachan.mipayhce.xposed.core.port.RoutingAction
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class HyperOs4NfcInjector(private val module: XposedModule) : NfcInjectionPort {

    @Volatile
    private var nfcContext: Context? = null

    @Volatile
    private var nfcServiceInstance: Any? = null

    @Volatile
    private var eventListener: NfcEventListener? = null

    @Volatile
    private var sendDataMethod: Method? = null

    @Volatile
    private var getDefaultSeSettingMethod: Method? = null

    @Volatile
    private var isNfcEnabledMethod: Method? = null

    @Volatile
    private var getNciVersionMethod: Method? = null

    @Volatile
    private var computeRoutingParametersMethod: Method? = null

    @Volatile
    private var commitRoutingMethod: Method? = null

    @Volatile
    private var applyRoutingExtMethod: Method? = null

    @Volatile
    private var walletSwitchBypass: Boolean = false

    @Volatile
    private var lastRfOnSentMs: Long = 0L

    private val bypassDefaultSeSpoof = ThreadLocal<Boolean>()
    private val routingLock = Any()
    private val uidModified = AtomicBoolean(false)
    private val atsModified = AtomicBoolean(false)
    private val routingExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MiPayHCE-Routing").apply { isDaemon = true }
    }

    private val aidRoutingInjector = AospAidRoutingInjector(module)
    private val hostEmulationInjector = AospHostEmulationInjector(module)

    override fun install(classLoader: ClassLoader, listener: NfcEventListener) {
        eventListener = listener
        hookNfcService(classLoader, listener)
        aidRoutingInjector.install(classLoader, listener)
        hostEmulationInjector.install(classLoader, listener)
    }

    override fun isSystemWalletSelected(): Boolean {
        if (walletSwitchBypass) return false
        val svc = nfcServiceInstance ?: return false
        val method = getDefaultSeSettingMethod ?: return false
        bypassDefaultSeSpoof.set(true)
        return try {
            val realSe = method.invoke(svc) as? Int
            realSe == AospNfcRoutingConstants.ROUTE_ESE
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to read real default SE setting", t)
            false
        } finally {
            bypassDefaultSeSpoof.remove()
        }
    }

    override fun sendApduResponse(data: ByteArray) {
        val svc = nfcServiceInstance ?: return
        val method = sendDataMethod ?: return
        try {
            method.invoke(svc, data)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "NfcService.sendData failed", t)
        }
    }

    override fun reapplyRouting(action: RoutingAction, reason: String) {
        routingExecutor.execute {
            synchronized(routingLock) {
                val instance = nfcServiceInstance ?: run {
                    module.log(
                        Log.WARN,
                        MiPayHceModule.TAG,
                        "reapplyRouting($reason) skipped: NfcService instance is null"
                    )
                    return@execute
                }
                val enabled = try {
                    (isNfcEnabledMethod?.invoke(instance) as? Boolean) ?: false
                } catch (_: Throwable) {
                    false
                }
                if (!enabled) {
                    module.log(Log.INFO, MiPayHceModule.TAG, "reapplyRouting($reason) skipped: NFC disabled")
                    return@execute
                }

                module.log(Log.INFO, MiPayHceModule.TAG, "reapplyRouting($reason): start")
                try {
                    val deviceHost = ReflectUtils.getField(instance, "mDeviceHost")
                    val target = eventListener?.getActiveTarget()
                    val isActivate = action == RoutingAction.APPLY_TARGET
                    val desiredUidBytes = if (isActivate) {
                        target?.customUidHex
                            ?.takeIf(NfcHexUtils::isValidUidHex)
                            ?.let(NfcHexUtils::parseHexBytes)
                    } else {
                        null
                    }
                    val desiredAtsBytes = if (isActivate) {
                        target?.customAtsHex
                            ?.takeIf(NfcHexUtils::isValidAtsHex)
                            ?.let(NfcHexUtils::parseHexBytes)
                    } else {
                        null
                    }

                    // Per Android/NCI spec:
                    // - On activate with custom UID -> set LA_NFCID1 to custom bytes
                    // - On activate with default UID -> explicitly reset LA_NFCID1 (len=0) to random UID
                    // - On restore -> reset LA_NFCID1 (len=0) if modified
                    val shouldUpdateUid = isActivate || uidModified.compareAndSet(true, false)
                    // - On activate with custom ATS -> set LA_HIST_BY / LI_A_RATS_TB1 / LI_A_RATS_TC1
                    // - On activate without custom ATS or on restore -> reset only if previously modified
                    val shouldUpdateAts = (isActivate && desiredAtsBytes != null) || atsModified.compareAndSet(true, false)

                    if (deviceHost != null) {
                        val clearEntry = deviceHost.javaClass.methods.firstOrNull { m ->
                            m.name == "clearRoutingEntry" &&
                                m.parameterTypes.size == 1 &&
                                m.parameterTypes[0] == Int::class.javaPrimitiveType
                        }
                        clearEntry?.invoke(deviceHost, 7)
                    } else {
                        module.log(Log.WARN, MiPayHceModule.TAG, "reapplyRouting: mDeviceHost is null")
                    }

                    val aidRoutingManager = ReflectUtils.getField(instance, "mAidRoutingManager")
                    if (aidRoutingManager != null) {
                        aidRoutingManager.javaClass.methods.firstOrNull {
                            it.name == "onNfccRoutingTableCleared" && it.parameterTypes.isEmpty()
                        }?.invoke(aidRoutingManager)
                    } else {
                        module.log(Log.WARN, MiPayHceModule.TAG, "reapplyRouting: mAidRoutingManager is null")
                    }

                    val cardEmulationManager = ReflectUtils.getField(instance, "mCardEmulationManager")
                    if (cardEmulationManager != null) {
                        cardEmulationManager.javaClass.methods.firstOrNull {
                            it.name == "onNfcEnabled" && it.parameterTypes.isEmpty()
                        }?.invoke(cardEmulationManager)
                    } else {
                        module.log(Log.WARN, MiPayHceModule.TAG, "reapplyRouting: mCardEmulationManager is null")
                    }

                    computeRoutingParametersMethod?.invoke(instance)
                    if (isActivate) {
                        try {
                            val handler = ReflectUtils.getField(instance, "mHandler") as? Handler
                            // Msg 1001 = TECH AUTO RECOVERY -> setDiscoveryTech(3, 3847), matching setDefaultWallet(0)
                            handler?.sendEmptyMessage(MSG_TECH_AUTO_RECOVERY)
                        } catch (t: Throwable) {
                            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to send MSG_TECH_AUTO_RECOVERY", t)
                        }
                    }
                    commitRoutingMethod?.invoke(instance)

                    // Apply LA_NFCID1 and ATS parameters after routing commits so routing/recovery cannot clobber them.
                    if (shouldUpdateUid || shouldUpdateAts) {
                        val discoveryPaused = setDiscoveryEnabled(instance, deviceHost, false)
                        if (shouldUpdateUid) {
                            val rc = if (desiredUidBytes != null) {
                                uidModified.set(true)
                                setCustomUid(desiredUidBytes)
                            } else {
                                if (isActivate) uidModified.set(true)
                                setCustomUid(null)
                            }
                            val label = if (desiredUidBytes != null) "custom=${target?.customUidHex}" else "random(default)"
                            module.log(
                                Log.INFO,
                                MiPayHceModule.TAG,
                                "NCI LA_NFCID1 $label -> rc=$rc (paused=$discoveryPaused)"
                            )
                        }
                        if (shouldUpdateAts) {
                            val atsRc = if (desiredAtsBytes != null) {
                                atsModified.set(true)
                                setCustomAts(desiredAtsBytes)
                            } else {
                                setCustomAts(null)
                            }
                            val atsLabel = if (desiredAtsBytes != null) "custom=${target?.customAtsHex}" else "default"
                            module.log(
                                Log.INFO,
                                MiPayHceModule.TAG,
                                "NCI ATS $atsLabel -> rc=$atsRc (paused=$discoveryPaused)"
                            )
                        }
                        try {
                            Thread.sleep(DISCOVERY_PAUSE_SLEEP_MS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                        if (discoveryPaused) {
                            setDiscoveryEnabled(instance, deviceHost, true)
                        }
                    }
                    module.log(Log.INFO, MiPayHceModule.TAG, "reapplyRouting($reason): done")
                } catch (t: Throwable) {
                    module.log(Log.ERROR, MiPayHceModule.TAG, "reapplyRouting($reason) failed", t)
                }
            }
        }
    }

    override fun resetRadioIdentity(reason: String) {
        routingExecutor.execute {
            synchronized(routingLock) {
                val shouldResetUid = uidModified.compareAndSet(true, false)
                val shouldResetAts = atsModified.compareAndSet(true, false)
                if (!shouldResetUid && !shouldResetAts) {
                    return@execute
                }
                val instance = nfcServiceInstance ?: run {
                    module.log(
                        Log.WARN,
                        MiPayHceModule.TAG,
                        "resetRadioIdentity($reason) skipped: NfcService instance is null"
                    )
                    return@execute
                }
                val enabled = try {
                    (isNfcEnabledMethod?.invoke(instance) as? Boolean) ?: false
                } catch (_: Throwable) {
                    false
                }
                if (!enabled) {
                    module.log(Log.INFO, MiPayHceModule.TAG, "resetRadioIdentity($reason) skipped: NFC disabled")
                    return@execute
                }

                try {
                    val deviceHost = ReflectUtils.getField(instance, "mDeviceHost")
                    val discoveryPaused = setDiscoveryEnabled(instance, deviceHost, false)
                    if (shouldResetUid) {
                        val rc = setCustomUid(null)
                        module.log(
                            Log.INFO,
                            MiPayHceModule.TAG,
                            "NCI LA_NFCID1 reset(random) [$reason] -> rc=$rc (paused=$discoveryPaused)"
                        )
                    }
                    if (shouldResetAts) {
                        val atsRc = setCustomAts(null)
                        module.log(
                            Log.INFO,
                            MiPayHceModule.TAG,
                            "NCI ATS reset(default) [$reason] -> rc=$atsRc (paused=$discoveryPaused)"
                        )
                    }
                    try {
                        Thread.sleep(DISCOVERY_PAUSE_SLEEP_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    if (discoveryPaused) {
                        setDiscoveryEnabled(instance, deviceHost, true)
                    }
                } catch (t: Throwable) {
                    module.log(Log.ERROR, MiPayHceModule.TAG, "resetRadioIdentity($reason) failed", t)
                }
            }
        }
    }

    override fun onDefaultCardRfActivated(target: ActiveHceTarget) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRfOnSentMs < RF_ON_DEBOUNCE_MS) return
        lastRfOnSentMs = now
        val ctx = nfcContext ?: return
        try {
            val rfOnIntent = Intent(ACTION_RF_ON).apply {
                setPackage(SharedConstants.PKG_TSM_CLIENT)
                putExtra(EXTRA_EVENT_SOURCE, VALUE_KEY_RF_ON)
            }
            ctx.startService(rfOnIntent)
            module.log(Log.INFO, MiPayHceModule.TAG, "Triggered TSM RF_ON event for default HCE card")
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to send RF_ON event to TSM client", t)
        }
    }

    private fun hookNfcService(classLoader: ClassLoader, listener: NfcEventListener) {
        try {
            val nfcServiceClass = classLoader.loadClass("com.android.nfc.NfcService")

            sendDataMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "sendData" && m.parameterTypes.size == 1 && m.parameterTypes[0] == ByteArray::class.java
            }?.apply { isAccessible = true }

            isNfcEnabledMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "isNfcEnabled" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            getNciVersionMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "getNciVersion" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            computeRoutingParametersMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "computeRoutingParameters" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            commitRoutingMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "commitRouting" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            applyRoutingExtMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "applyRouting_ext" &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }?.apply { isAccessible = true }

            for (ctor in nfcServiceClass.declaredConstructors) {
                module.hook(ctor).intercept { chain ->
                    val result = chain.proceed()
                    captureNfcService(chain.thisObject, chain.args, listener)
                    result
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "getDefaultSeSetting" && it.parameterTypes.isEmpty()
            }?.let { m ->
                getDefaultSeSettingMethod = m.apply { isAccessible = true }
                module.hook(m).intercept { chain ->
                    if (bypassDefaultSeSpoof.get() != true && listener.getActiveTarget() != null) {
                        return@intercept AospNfcRoutingConstants.ROUTE_HOST
                    }
                    chain.proceed()
                }
            }

            hookSeRoutingBridge(classLoader, nfcServiceClass, listener)

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "GetDefaultRouteEntry" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (listener.getActiveTarget() != null) {
                        return@intercept AospNfcRoutingConstants.HOST_DEFAULT_ROUTE_ENTRY
                    }
                    chain.proceed()
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "getConfiguredDefaultRouteEntry" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (listener.getActiveTarget() != null) {
                        return@intercept AospNfcRoutingConstants.HOST_DEFAULT_ROUTE_ENTRY
                    }
                    chain.proceed()
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "computeAndSetRoutingParameters" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (listener.getActiveTarget() != null) {
                        applyHostProtocolAndTechRouting(chain.thisObject)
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
                    if (screenState >= 2 && listener.getActiveTarget() != null) {
                        val readerParams = ReflectUtils.getField(chain.thisObject, "mReaderModeParams")
                        if (readerParams == null) {
                            ReflectUtils.setField(result, "mEnableHostRouting", true)
                        }
                    }
                    result
                }
            }

            module.log(Log.INFO, MiPayHceModule.TAG, "Installed HyperOS 4 NfcService hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook NfcService", t)
        }
    }

    private fun hookSeRoutingBridge(
        classLoader: ClassLoader,
        nfcServiceClass: Class<*>,
        listener: NfcEventListener
    ) {
        var getSeRoutingHooked = false
        var setSeRoutingHooked = false

        try {
            val miNfcAdapterClass = classLoader.loadClass("com.android.nfc.NfcService\$MiNfcAdapterService")
            val (nextGet, nextSet) = tryHookSeRoutingMethods(
                miNfcAdapterClass,
                getSeRoutingHooked,
                setSeRoutingHooked,
                listener
            )
            getSeRoutingHooked = nextGet
            setSeRoutingHooked = nextSet
        } catch (t: Throwable) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "Direct MiNfcAdapterService lookup failed, falling back to declaredClasses",
                t
            )
        }

        if (!getSeRoutingHooked || !setSeRoutingHooked) {
            for (innerClass in nfcServiceClass.declaredClasses) {
                try {
                    val (nextGet, nextSet) = tryHookSeRoutingMethods(
                        innerClass,
                        getSeRoutingHooked,
                        setSeRoutingHooked,
                        listener
                    )
                    getSeRoutingHooked = nextGet
                    setSeRoutingHooked = nextSet
                } catch (_: Throwable) {
                }
                if (getSeRoutingHooked && setSeRoutingHooked) break
            }
        }

        if (!getSeRoutingHooked) {
            module.log(Log.WARN, MiPayHceModule.TAG, "getSeRouting() not found in NfcService inner classes")
        }
        if (!setSeRoutingHooked) {
            module.log(Log.WARN, MiPayHceModule.TAG, "setSeRouting(int) not found in NfcService inner classes")
        }
    }

    /**
     * External callers (e.g. MiNfcAdapter.getSeRouting() from com.miui.tsmclient) must see
     * the real system default wallet setting, otherwise DoubleClickActivity prompts to set
     * Mi Wallet as default. Also observe setSeRouting(int) so switching to HCE Wallet
     * suspends MiPayHCE and restores native Android behavior (routing, UID/ATS, RF_ON).
     */
    private fun tryHookSeRoutingMethods(
        candidateClass: Class<*>,
        getHooked: Boolean,
        setHooked: Boolean,
        listener: NfcEventListener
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
                module.log(
                    Log.INFO,
                    MiPayHceModule.TAG,
                    "Installed getSeRouting() bypass on ${candidateClass.simpleName}"
                )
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
                    val nowMiWallet = isSystemWalletSelected()
                    module.log(
                        Log.INFO,
                        MiPayHceModule.TAG,
                        "System wallet changed: seId=$seId, isMiWallet=$nowMiWallet"
                    )
                    listener.onSystemWalletChanged(nowMiWallet)
                    result
                }
                nextSetHooked = true
                module.log(
                    Log.INFO,
                    MiPayHceModule.TAG,
                    "Installed setSeRouting(int) listener on ${candidateClass.simpleName}"
                )
            }
        }

        return nextGetHooked to nextSetHooked
    }

    private fun captureNfcService(instance: Any?, args: List<Any?>, listener: NfcEventListener) {
        if (instance != null) {
            nfcServiceInstance = instance
        }
        val ctx = args.firstOrNull { it is Context } as? Context
            ?: instance?.let { ReflectUtils.getField(it, "mContext") as? Context }
        if (ctx != null) {
            nfcContext = ctx
            listener.onNfcServiceReady(ctx)
        }
    }

    private fun applyHostProtocolAndTechRouting(nfcService: Any?) {
        val instance = nfcService ?: return
        try {
            val deviceHost = ReflectUtils.getField(instance, "mDeviceHost") ?: return
            val setRoutingEntry = deviceHost.javaClass.methods.firstOrNull { m ->
                m.name == "setRoutingEntry" &&
                    m.parameterTypes.size == 4 &&
                    m.parameterTypes.all { it == Int::class.javaPrimitiveType }
            } ?: return

            val nciVersion = try {
                (getNciVersionMethod?.invoke(instance) as? Int) ?: -1
            } catch (_: Throwable) {
                -1
            }
            if (nciVersion == 16) {
                setRoutingEntry.invoke(
                    deviceHost,
                    2,
                    32,
                    AospNfcRoutingConstants.ROUTE_HOST,
                    AospNfcRoutingConstants.POWER_STATE_HOST_ALL
                )
                setRoutingEntry.invoke(deviceHost, 2, 4, AospNfcRoutingConstants.ROUTE_HOST, 1)
            }
            // Type 2 = protocol route, Value 1 = ISO-DEP, Route = 0 (HOST), Power = 0x39
            setRoutingEntry.invoke(
                deviceHost,
                2,
                1,
                AospNfcRoutingConstants.ROUTE_HOST,
                AospNfcRoutingConstants.POWER_STATE_HOST_ALL
            )
            // Type 1 = tech route, Value 7 = Tech A/B/F, Route = 0 (HOST), Power = 0x39 (matches setDefaultWallet(0))
            setRoutingEntry.invoke(
                deviceHost,
                1,
                7,
                AospNfcRoutingConstants.ROUTE_HOST,
                AospNfcRoutingConstants.POWER_STATE_HOST_ALL
            )
            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "Applied HOST Protocol(ISO-DEP) + Tech(A/B/F) routing " +
                    "(power=0x${AospNfcRoutingConstants.POWER_STATE_HOST_ALL.toString(16)}, nci=$nciVersion)"
            )
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to apply HOST protocol/tech routing", t)
        }
    }

    private fun setDiscoveryEnabled(nfcService: Any, deviceHost: Any?, enable: Boolean): Boolean {
        return try {
            val applyExt = applyRoutingExtMethod
            if (applyExt != null) {
                applyExt.invoke(nfcService, enable)
                true
            } else if (!enable && deviceHost != null) {
                val disable = deviceHost.javaClass.methods.firstOrNull {
                    it.name == "disableDiscovery" && it.parameterTypes.isEmpty()
                }
                disable?.invoke(deviceHost)
                disable != null
            } else {
                false
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "setDiscoveryEnabled($enable) failed", t)
            false
        }
    }

    companion object {
        private const val MSG_TECH_AUTO_RECOVERY = 1001
        private const val DISCOVERY_PAUSE_SLEEP_MS = 30L
        private const val RF_ON_DEBOUNCE_MS = 2_000L
        private const val ACTION_RF_ON = "com.miui.nfc.action.RF_ON"
        private const val EXTRA_EVENT_SOURCE = "event_source"
        private const val VALUE_KEY_RF_ON = "key_rf_on"
    }
}
