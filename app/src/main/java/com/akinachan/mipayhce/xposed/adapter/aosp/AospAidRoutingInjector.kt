package com.akinachan.mipayhce.xposed.adapter.aosp

import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.NfcEventListener
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Constructor
import java.util.HashMap

class AospAidRoutingInjector(private val module: XposedModule) {

    private var aidEntryCtor: Constructor<*>? = null

    fun install(classLoader: ClassLoader, listener: NfcEventListener) {
        try {
            val armClass = classLoader.loadClass("com.android.nfc.cardemulation.AidRoutingManager")
            val aidEntryClass = classLoader.loadClass("com.android.nfc.cardemulation.AidRoutingManager\$AidEntry")
            aidEntryCtor = aidEntryClass.getDeclaredConstructor(armClass).apply { isAccessible = true }

            val configureMethod = armClass.declaredMethods.firstOrNull { m ->
                m.name == "configureRouting" &&
                    m.parameterTypes.size == 2 &&
                    m.parameterTypes[0] == HashMap::class.java &&
                    m.parameterTypes[1] == Boolean::class.javaPrimitiveType
            } ?: return

            module.hook(configureMethod).intercept { chain ->
                val target = listener.getActiveTarget() ?: return@intercept chain.proceed()
                val manager = chain.thisObject ?: return@intercept chain.proceed()
                val originalMap = chain.getArg(0) as? HashMap<*, *> ?: return@intercept chain.proceed()

                val modifiedMap = HashMap<String, Any>()
                for ((rawKey, rawValue) in originalMap) {
                    val aid = rawKey as? String ?: continue
                    val entry = rawValue ?: continue
                    val isOnHost = (ReflectUtils.getField(entry, "isOnHost") as? Boolean) == true
                    if (isOnHost) {
                        ReflectUtils.setField(entry, "route", AospNfcRoutingConstants.ROUTE_HOST)
                        ReflectUtils.setField(entry, "power", AospNfcRoutingConstants.POWER_STATE_HOST_ALL)
                        modifiedMap[aid] = entry
                    }
                }

                val ctor = aidEntryCtor
                if (ctor != null) {
                    for (rawAid in target.aids) {
                        val aid = rawAid.trim().uppercase()
                        if (aid.isEmpty()) continue
                        val entry = ctor.newInstance(manager)
                        ReflectUtils.setField(entry, "isOnHost", true)
                        ReflectUtils.setField(entry, "offHostSE", null)
                        ReflectUtils.setField(entry, "route", AospNfcRoutingConstants.ROUTE_HOST)
                        ReflectUtils.setField(entry, "power", AospNfcRoutingConstants.POWER_STATE_HOST_ALL)
                        val aidInfo = when {
                            aid.endsWith("*") -> AospNfcRoutingConstants.AID_INFO_PREFIX
                            aid.endsWith("#") -> AospNfcRoutingConstants.AID_INFO_SUBSET
                            else -> AospNfcRoutingConstants.AID_INFO_EXACT
                        }
                        ReflectUtils.setField(entry, "aidInfo", aidInfo)
                        modifiedMap[aid] = entry
                    }
                }

                val prevRouteMap = ReflectUtils.getField(manager, "mRouteForAid") as? Map<*, *>
                val wasCleared = prevRouteMap == null || prevRouteMap.isEmpty()
                val prevDefaultRoute = ReflectUtils.getField(manager, "mDefaultRoute") as? Int
                val defaultRouteChanged =
                    prevDefaultRoute != null && prevDefaultRoute != AospNfcRoutingConstants.ROUTE_HOST
                if (defaultRouteChanged) {
                    ReflectUtils.setField(manager, "mDefaultRoute", AospNfcRoutingConstants.ROUTE_HOST)
                    ReflectUtils.setField(manager, "mPowerEmptyAid", -1)
                }

                val force = (chain.getArg(1) as? Boolean) ?: false
                val effectiveForce = force || wasCleared || defaultRouteChanged
                chain.proceed(arrayOf<Any?>(modifiedMap, effectiveForce))
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed AOSP AidRoutingManager hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook AidRoutingManager", t)
        }
    }
}
