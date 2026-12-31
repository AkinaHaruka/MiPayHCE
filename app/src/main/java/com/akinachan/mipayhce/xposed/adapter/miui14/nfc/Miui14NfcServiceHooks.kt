package com.akinachan.mipayhce.xposed.adapter.miui14.nfc

import android.content.Context
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.aosp.AospNfcRoutingConstants
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.NfcEventListener
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method

internal class Miui14NfcServiceHooks(
    private val module: XposedModule,
    private val routingExecutor: Miui14NfcRoutingExecutor
) {
    @Volatile
    var nfcContext: Context? = null
        private set

    @Volatile
    var nfcServiceInstance: Any? = null
        private set

    @Volatile
    private var sendDataMethod: Method? = null

    @Volatile
    private var getDefaultSeSettingMethod: Method? = null

    @Volatile
    private var walletSwitchBypass: Boolean = false

    private val bypassDefaultSeSpoof = ThreadLocal<Boolean>()

    fun isWalletSwitchBypassed(): Boolean = walletSwitchBypass || bypassDefaultSeSpoof.get() == true

    fun install(classLoader: ClassLoader, listener: NfcEventListener) {
        try {
            val nfcServiceClass = classLoader.loadClass("com.android.nfc.NfcService")

            sendDataMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "sendData" && m.parameterTypes.size == 1 && m.parameterTypes[0] == ByteArray::class.java
            }?.apply { isAccessible = true }

            routingExecutor.isNfcEnabledMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "isNfcEnabled" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingExecutor.getNciVersionMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "getNciVersion" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingExecutor.computeRoutingParametersMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "computeRoutingParameters" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingExecutor.commitRoutingMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "commitRouting" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingExecutor.applyRoutingExtMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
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
                    if (!isWalletSwitchBypassed() && listener.getActiveTarget() != null) {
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
                    if (!walletSwitchBypass && listener.getActiveTarget() != null) {
                        return@intercept AospNfcRoutingConstants.HOST_DEFAULT_ROUTE_ENTRY
                    }
                    chain.proceed()
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "getConfiguredDefaultRouteEntry" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (!walletSwitchBypass && listener.getActiveTarget() != null) {
                        return@intercept AospNfcRoutingConstants.HOST_DEFAULT_ROUTE_ENTRY
                    }
                    chain.proceed()
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "computeAndSetRoutingParameters" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (!walletSwitchBypass && listener.getActiveTarget() != null) {
                        routingExecutor.applyHostProtocolAndTechRouting(chain.thisObject)
                        return@intercept null
                    }
                    chain.proceed()
                }
            }

            // MIUI 14 ScreenStateHelper constants:
            // UNKNOWN = 0, OFF_UNLOCKED = 1, OFF_LOCKED = 2, ON_LOCKED = 4, ON_UNLOCKED = 8.
            // Enable host routing for screenState >= 1 so screen-off HCE remains active.
            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "computeDiscoveryParameters" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val result = chain.proceed() ?: return@intercept null
                    val screenState = (chain.getArg(0) as? Int) ?: 0
                    if (screenState >= 1 && listener.getActiveTarget() != null) {
                        val readerParams = ReflectUtils.getField(chain.thisObject, "mReaderModeParams")
                        if (readerParams == null) {
                            ReflectUtils.setField(result, "mEnableHostRouting", true)
                        }
                    }
                    result
                }
            }

            module.log(Log.INFO, MiPayHceModule.TAG, "Installed MIUI 14 NfcService hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook MIUI 14 NfcService", t)
        }
    }

    fun isSystemWalletSelected(): Boolean {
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

    fun sendApduResponse(data: ByteArray) {
        val svc = nfcServiceInstance ?: return
        val method = sendDataMethod ?: return
        try {
            method.invoke(svc, data)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "NfcService.sendData failed", t)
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
                        "MIUI 14 system wallet changed: seId=$seId, isMiWallet=$nowMiWallet"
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
}
