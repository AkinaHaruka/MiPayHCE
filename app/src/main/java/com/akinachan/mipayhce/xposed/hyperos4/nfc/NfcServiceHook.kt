package com.akinachan.mipayhce.xposed.hyperos4.nfc

import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.nfc.BaseNfcServiceHook
import io.github.libxposed.api.XposedModule

class NfcServiceHook(module: XposedModule) : BaseNfcServiceHook(module) {

    override fun hookSeRoutingBridge(classLoader: ClassLoader, nfcServiceClass: Class<*>) {
        var getSeRoutingHooked = false
        var setSeRoutingHooked = false

        try {
            val miNfcAdapterClass = classLoader.loadClass("com.android.nfc.NfcService\$MiNfcAdapterService")
            val (nextGet, nextSet) = tryHookSeRoutingMethods(miNfcAdapterClass, getSeRoutingHooked, setSeRoutingHooked)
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
                    val (nextGet, nextSet) = tryHookSeRoutingMethods(innerClass, getSeRoutingHooked, setSeRoutingHooked)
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
}
