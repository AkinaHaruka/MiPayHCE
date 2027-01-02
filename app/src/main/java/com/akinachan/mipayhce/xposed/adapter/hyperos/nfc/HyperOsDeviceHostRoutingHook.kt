package com.akinachan.mipayhce.xposed.adapter.hyperos.nfc

import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.aosp.AospNfcRoutingConstants
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hooks `mDeviceHost.setRoutingEntry(type, value, route, power)` so that while
 * `computeAndSetRoutingParameters()` runs inside [withForcedHostRouting], protocol
 * and technology routes keep the ROM's native type/value codes while redirecting
 * to HOST (0x00).
 */
internal class HyperOsDeviceHostRoutingHook(private val module: XposedModule) {

    private val installed = AtomicBoolean(false)
    private val forceHostRoutingEntries = ThreadLocal<Boolean>()

    val isInstalled: Boolean
        get() = installed.get()

    fun ensureInstalled(nfcService: Any?) {
        if (installed.get()) return
        val deviceHost = ReflectUtils.getField(nfcService ?: return, "mDeviceHost") ?: return
        var cls: Class<*>? = deviceHost.javaClass
        var method: Method? = null
        while (cls != null && method == null) {
            method = cls.declaredMethods.firstOrNull { m ->
                m.name == "setRoutingEntry" &&
                    m.parameterTypes.size == 4 &&
                    m.parameterTypes.all { it == Int::class.javaPrimitiveType }
            }
            cls = cls.superclass
        }
        val target = method ?: return
        if (!installed.compareAndSet(false, true)) return
        try {
            module.hook(target).intercept { chain ->
                if (forceHostRoutingEntries.get() == true) {
                    val type = (chain.getArg(0) as? Int) ?: return@intercept chain.proceed()
                    val value = (chain.getArg(1) as? Int) ?: return@intercept chain.proceed()
                    val power = if (type == 2 && value == 4) 1 else AospNfcRoutingConstants.POWER_STATE_HOST_ALL
                    return@intercept chain.proceed(
                        arrayOf<Any?>(type, value, AospNfcRoutingConstants.ROUTE_HOST, power)
                    )
                }
                chain.proceed()
            }
            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "Installed DeviceHost.setRoutingEntry host-routing rewrite hook on ${deviceHost.javaClass.simpleName}"
            )
        } catch (t: Throwable) {
            installed.set(false)
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "Failed to hook DeviceHost.setRoutingEntry",
                t
            )
        }
    }

    inline fun <T> withForcedHostRouting(block: () -> T): T {
        forceHostRoutingEntries.set(true)
        return try {
            block()
        } finally {
            forceHostRoutingEntries.remove()
        }
    }
}
