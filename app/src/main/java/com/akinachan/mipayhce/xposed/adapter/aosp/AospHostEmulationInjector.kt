package com.akinachan.mipayhce.xposed.adapter.aosp

import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.core.port.NfcEventListener
import io.github.libxposed.api.XposedModule

class AospHostEmulationInjector(private val module: XposedModule) {

    fun install(classLoader: ClassLoader, listener: NfcEventListener) {
        try {
            val hemClass = classLoader.loadClass("com.android.nfc.cardemulation.HostEmulationManager")

            hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationActivated" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    listener.onRfSessionActivated()
                    chain.proceed()
                }
            }

            hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationData" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == ByteArray::class.java
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val apdu = chain.getArg(0) as? ByteArray ?: return@intercept chain.proceed()
                    if (listener.onApduReceived(apdu)) {
                        null
                    } else {
                        chain.proceed()
                    }
                }
            }

            hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationDeactivated" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    listener.onRfSessionDeactivated()
                    chain.proceed()
                }
            }

            module.log(Log.INFO, MiPayHceModule.TAG, "Installed AOSP HostEmulationManager hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook HostEmulationManager", t)
        }
    }
}
