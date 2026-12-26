package com.akinachan.mipayhce.xposed.hyperos3.nfc

import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.nfc.BaseNfcServiceHook
import io.github.libxposed.api.XposedModule

class NfcServiceHook(module: XposedModule) : BaseNfcServiceHook(module) {

    override fun hookSeRoutingBridge(classLoader: ClassLoader, nfcServiceClass: Class<*>) {
        var getSeRoutingHooked = false
        var setSeRoutingHooked = false

        for (innerClass in nfcServiceClass.declaredClasses) {
            val (nextGet, nextSet) = tryHookSeRoutingMethods(innerClass, getSeRoutingHooked, setSeRoutingHooked)
            getSeRoutingHooked = nextGet
            setSeRoutingHooked = nextSet
        }

        if (!getSeRoutingHooked) {
            module.log(Log.WARN, MiPayHceModule.TAG, "getSeRouting() not found in NfcService declaredClasses")
        }
        if (!setSeRoutingHooked) {
            module.log(Log.WARN, MiPayHceModule.TAG, "setSeRouting(int) not found in NfcService declaredClasses")
        }
    }
}
