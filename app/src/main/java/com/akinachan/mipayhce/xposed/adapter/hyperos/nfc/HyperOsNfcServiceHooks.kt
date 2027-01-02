package com.akinachan.mipayhce.xposed.adapter.hyperos.nfc

import android.content.Context
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.aosp.AospNfcRoutingConstants
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.NfcEventListener
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method

internal class HyperOsNfcServiceHooks(
    private val module: XposedModule,
    private val routingExecutor: HyperOsNfcRoutingExecutor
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
    private val deviceHostRoutingHook = HyperOsDeviceHostRoutingHook(module)
    private val seRoutingBridge = HyperOsSeRoutingBridge(module)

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
                    if (bypassDefaultSeSpoof.get() != true && listener.getActiveTarget() != null) {
                        return@intercept AospNfcRoutingConstants.ROUTE_HOST
                    }
                    chain.proceed()
                }
            }

            seRoutingBridge.install(
                classLoader = classLoader,
                nfcServiceClass = nfcServiceClass,
                listener = listener,
                runBypassingDefaultSeSpoof = { block ->
                    bypassDefaultSeSpoof.set(true)
                    try {
                        block()
                    } finally {
                        bypassDefaultSeSpoof.remove()
                    }
                },
                setWalletSwitchBypass = { bypass -> walletSwitchBypass = bypass },
                isSystemWalletSelected = ::isSystemWalletSelected
            )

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
                        deviceHostRoutingHook.ensureInstalled(chain.thisObject)
                        if (deviceHostRoutingHook.isInstalled) {
                            return@intercept deviceHostRoutingHook.withForcedHostRouting {
                                val res = chain.proceed()
                                module.log(
                                    Log.INFO,
                                    MiPayHceModule.TAG,
                                    "Applied HOST Protocol + Tech routing via native setRoutingEntry rewrite"
                                )
                                res
                            }
                        }
                        routingExecutor.applyHostProtocolAndTechRouting(chain.thisObject)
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

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "routeAids" &&
                    it.parameterTypes.size == 4 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[2] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[3] == Int::class.javaPrimitiveType
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (listener.getActiveTarget() != null) {
                        val aid = chain.getArg(0) as? String
                        if (aid != null && aid.isEmpty()) {
                            val aidInfo = (chain.getArg(2) as? Int) ?: AospNfcRoutingConstants.AID_INFO_PREFIX
                            return@intercept chain.proceed(
                                arrayOf<Any?>(
                                    "",
                                    AospNfcRoutingConstants.ROUTE_HOST,
                                    aidInfo,
                                    AospNfcRoutingConstants.POWER_STATE_HOST_ALL
                                )
                            )
                        }
                    }
                    chain.proceed()
                }
            }

            module.log(Log.INFO, MiPayHceModule.TAG, "Installed HyperOS NfcService hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook NfcService", t)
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

    private fun captureNfcService(instance: Any?, args: List<Any?>, listener: NfcEventListener) {
        if (instance != null) {
            nfcServiceInstance = instance
            deviceHostRoutingHook.ensureInstalled(instance)
        }
        val ctx = args.firstOrNull { it is Context } as? Context
            ?: instance?.let { ReflectUtils.getField(it, "mContext") as? Context }
        if (ctx != null) {
            nfcContext = ctx
            listener.onNfcServiceReady(ctx)
        }
    }
}
