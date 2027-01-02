package com.akinachan.mipayhce.xposed.adapter.hyperos.nfc

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.akinachan.mipayhce.data.model.NfcHexUtils
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.aosp.AospNfcRoutingConstants
import com.akinachan.mipayhce.xposed.adapter.hyperos.HyperOsSystemAdapter
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.nfc.state.ActiveHceTarget
import com.akinachan.mipayhce.xposed.core.port.RoutingAction
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class HyperOsNfcRoutingExecutor(
    private val module: XposedModule,
    private val setCustomUid: (ByteArray?) -> Int,
    private val setCustomAts: (ByteArray?) -> Int
) {
    @Volatile
    var isNfcEnabledMethod: Method? = null

    @Volatile
    var getNciVersionMethod: Method? = null

    @Volatile
    var computeRoutingParametersMethod: Method? = null

    @Volatile
    var commitRoutingMethod: Method? = null

    @Volatile
    var applyRoutingExtMethod: Method? = null

    private val routingLock = Any()
    private val uidModified = AtomicBoolean(false)
    private val atsModified = AtomicBoolean(false)
    private val routingExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MiPayHCE-Routing").apply { isDaemon = true }
    }

    fun applyHostProtocolAndTechRouting(nfcService: Any?) {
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
            // Tech route type: HyperOS 4 (Android 17) uses type 4; HyperOS 3 uses type 1
            val techType = if (HyperOsSystemAdapter.isHyperOs4OrHigher()) 4 else 1
            setRoutingEntry.invoke(
                deviceHost,
                techType,
                7,
                AospNfcRoutingConstants.ROUTE_HOST,
                AospNfcRoutingConstants.POWER_STATE_HOST_ALL
            )
            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "Applied HOST Protocol(ISO-DEP) + Tech(A/B/F) routing " +
                    "(techType=$techType, power=0x${AospNfcRoutingConstants.POWER_STATE_HOST_ALL.toString(16)}, nci=$nciVersion)"
            )
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to apply HOST protocol/tech routing", t)
        }
    }

    fun reapplyRouting(
        nfcServiceProvider: () -> Any?,
        activeTargetProvider: () -> ActiveHceTarget?,
        action: RoutingAction,
        reason: String
    ) {
        routingExecutor.execute {
            synchronized(routingLock) {
                val instance = nfcServiceProvider() ?: run {
                    module.log(
                        Log.WARN,
                        MiPayHceModule.TAG,
                        "reapplyRouting($reason) skipped: NfcService instance is null"
                    )
                    return@execute
                }
                if (!isNfcEnabled(instance)) {
                    module.log(Log.INFO, MiPayHceModule.TAG, "reapplyRouting($reason) skipped: NFC disabled")
                    return@execute
                }

                module.log(Log.INFO, MiPayHceModule.TAG, "reapplyRouting($reason): start")
                try {
                    val deviceHost = ReflectUtils.getField(instance, "mDeviceHost")
                    val target = activeTargetProvider()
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

                    clearAndRebuildRoutingTable(instance, deviceHost, isActivate)

                    // Apply LA_NFCID1 and ATS parameters after routing commits so routing/recovery cannot clobber them.
                    if (shouldUpdateUid || shouldUpdateAts) {
                        applyRadioIdentityWithDiscoveryPause(
                            instance = instance,
                            deviceHost = deviceHost,
                            shouldUpdateUid = shouldUpdateUid,
                            desiredUidBytes = desiredUidBytes,
                            uidLabel = if (desiredUidBytes != null) "custom=${target?.customUidHex}" else "random(default)",
                            markUidModified = isActivate,
                            shouldUpdateAts = shouldUpdateAts,
                            desiredAtsBytes = desiredAtsBytes,
                            atsLabel = if (desiredAtsBytes != null) "custom=${target?.customAtsHex}" else "default"
                        )
                    }
                    module.log(Log.INFO, MiPayHceModule.TAG, "reapplyRouting($reason): done")
                } catch (t: Throwable) {
                    module.log(Log.ERROR, MiPayHceModule.TAG, "reapplyRouting($reason) failed", t)
                }
            }
        }
    }

    fun resetRadioIdentity(nfcServiceProvider: () -> Any?, reason: String) {
        routingExecutor.execute {
            synchronized(routingLock) {
                val shouldResetUid = uidModified.compareAndSet(true, false)
                val shouldResetAts = atsModified.compareAndSet(true, false)
                if (!shouldResetUid && !shouldResetAts) {
                    return@execute
                }
                val instance = nfcServiceProvider() ?: run {
                    module.log(
                        Log.WARN,
                        MiPayHceModule.TAG,
                        "resetRadioIdentity($reason) skipped: NfcService instance is null"
                    )
                    return@execute
                }
                if (!isNfcEnabled(instance)) {
                    module.log(Log.INFO, MiPayHceModule.TAG, "resetRadioIdentity($reason) skipped: NFC disabled")
                    return@execute
                }

                try {
                    val deviceHost = ReflectUtils.getField(instance, "mDeviceHost")
                    applyRadioIdentityWithDiscoveryPause(
                        instance = instance,
                        deviceHost = deviceHost,
                        shouldUpdateUid = shouldResetUid,
                        desiredUidBytes = null,
                        uidLabel = "reset(random) [$reason]",
                        markUidModified = false,
                        shouldUpdateAts = shouldResetAts,
                        desiredAtsBytes = null,
                        atsLabel = "reset(default) [$reason]"
                    )
                } catch (t: Throwable) {
                    module.log(Log.ERROR, MiPayHceModule.TAG, "resetRadioIdentity($reason) failed", t)
                }
            }
        }
    }

    private fun clearAndRebuildRoutingTable(instance: Any, deviceHost: Any?, isActivate: Boolean) {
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
        val handler = ReflectUtils.getField(instance, "mHandler") as? Handler
        if (isActivate && deviceHost != null) {
            val applyEmptyAidRoute = Runnable {
                try {
                    val setEmptyAidRoute = deviceHost.javaClass.methods.firstOrNull { m ->
                        m.name == "setEmptyAidRoute" &&
                            m.parameterTypes.size == 1 &&
                            m.parameterTypes[0] == Int::class.javaPrimitiveType
                    }
                    setEmptyAidRoute?.invoke(deviceHost, AospNfcRoutingConstants.HOST_DEFAULT_ROUTE_ENTRY)
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "Failed to call setEmptyAidRoute(0x0039)", t)
                }
            }
            if (handler != null) {
                handler.post(applyEmptyAidRoute)
            } else {
                applyEmptyAidRoute.run()
            }
        }
        commitRoutingMethod?.invoke(instance)
        if (handler != null && handler.looper != Looper.myLooper()) {
            val latch = CountDownLatch(1)
            if (handler.post { latch.countDown() }) {
                try {
                    latch.await(HANDLER_DRAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }

    private fun applyRadioIdentityWithDiscoveryPause(
        instance: Any,
        deviceHost: Any?,
        shouldUpdateUid: Boolean,
        desiredUidBytes: ByteArray?,
        uidLabel: String,
        markUidModified: Boolean,
        shouldUpdateAts: Boolean,
        desiredAtsBytes: ByteArray?,
        atsLabel: String
    ) {
        val discoveryPaused = setDiscoveryEnabled(instance, deviceHost, false)
        if (shouldUpdateUid) {
            val rc = if (desiredUidBytes != null) {
                uidModified.set(true)
                setCustomUid(desiredUidBytes)
            } else {
                if (markUidModified) uidModified.set(true)
                setCustomUid(null)
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "NCI LA_NFCID1 $uidLabel -> rc=$rc (paused=$discoveryPaused)")
        }
        if (shouldUpdateAts) {
            val atsRc = if (desiredAtsBytes != null) {
                atsModified.set(true)
                setCustomAts(desiredAtsBytes)
            } else {
                setCustomAts(null)
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "NCI ATS $atsLabel -> rc=$atsRc (paused=$discoveryPaused)")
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

    private fun isNfcEnabled(instance: Any): Boolean {
        return try {
            (isNfcEnabledMethod?.invoke(instance) as? Boolean) ?: false
        } catch (_: Throwable) {
            false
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
        private const val HANDLER_DRAIN_TIMEOUT_MS = 500L
    }
}
