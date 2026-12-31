package com.akinachan.mipayhce.xposed.adapter.miui14.nfc

import android.os.Handler
import android.util.Log
import com.akinachan.mipayhce.data.model.NfcHexUtils
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.aosp.AospNfcRoutingConstants
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.nfc.state.ActiveHceTarget
import com.akinachan.mipayhce.xposed.core.port.RoutingAction
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal class Miui14NfcRoutingExecutor(
    private val module: XposedModule,
    private val tmsChipHooks: Miui14TmsChipHooks,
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
        Thread(runnable, "MiPayHCE-MIUI14-Routing").apply { isDaemon = true }
    }

    fun applyHostProtocolAndTechRouting(nfcService: Any?) {
        val instance = nfcService ?: return
        if (tmsChipHooks.isTmsChip(instance)) {
            tmsChipHooks.applyHostRoutes(instance)
            return
        }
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
            // Type 1 = tech route, Value 7 = Tech A/B/F, Route = 0 (HOST), Power = 0x39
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
                "Applied MIUI 14 NXP HOST Protocol(ISO-DEP) + Tech(A/B/F) routing " +
                    "(power=0x${AospNfcRoutingConstants.POWER_STATE_HOST_ALL.toString(16)}, nci=$nciVersion)"
            )
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to apply MIUI 14 HOST protocol/tech routing", t)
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

                    val shouldUpdateUid = isActivate || uidModified.compareAndSet(true, false)
                    val shouldUpdateAts = (isActivate && desiredAtsBytes != null) || atsModified.compareAndSet(true, false)

                    clearAndRebuildRoutingTable(instance, deviceHost, isActivate)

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
        if (tmsChipHooks.isTmsChip(instance)) {
            rebuildTmsRoutingTable(instance, isActivate)
            return
        }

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
            sendTechAutoRecovery(instance)
        }
        commitRoutingMethod?.invoke(instance)
    }

    private fun rebuildTmsRoutingTable(instance: Any, isActivate: Boolean) {
        computeRoutingParametersMethod?.invoke(instance)
        val rebuilt = tmsChipHooks.rebuildTmsRouting(instance)
        if (!rebuilt) {
            // Fallback if TmsNfcService.updateRoutingTable() wasn't invokable
            val aidRoutingManager = ReflectUtils.getField(instance, "mAidRoutingManager")
            aidRoutingManager?.javaClass?.methods?.firstOrNull {
                it.name == "onNfccRoutingTableCleared" && it.parameterTypes.isEmpty()
            }?.invoke(aidRoutingManager)
            val cardEmulationManager = ReflectUtils.getField(instance, "mCardEmulationManager")
            cardEmulationManager?.javaClass?.methods?.firstOrNull {
                it.name == "onRoutingTableChanged" && it.parameterTypes.isEmpty()
            }?.invoke(cardEmulationManager)
        }
        if (isActivate) {
            sendTechAutoRecovery(instance)
        }
        commitRoutingMethod?.invoke(instance)
    }

    private fun sendTechAutoRecovery(instance: Any) {
        try {
            val handler = ReflectUtils.getField(instance, "mHandler") as? Handler
            handler?.sendEmptyMessage(MSG_TECH_AUTO_RECOVERY)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to send MSG_TECH_AUTO_RECOVERY", t)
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
    }
}
