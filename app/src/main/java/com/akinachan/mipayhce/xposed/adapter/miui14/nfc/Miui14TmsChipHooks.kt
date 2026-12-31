package com.akinachan.mipayhce.xposed.adapter.miui14.nfc

import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.aosp.AospNfcRoutingConstants
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.NfcEventListener
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method

/**
 * Handles MIUI 14 devices equipped with Tsinghua Tongfang TMS NFC chips (`mIsTmsChip == true`).
 *
 * Unlike NXP chips where `NfcService` writes routing entries directly via `DeviceHost.setRoutingEntry`,
 * MIUI 14 TMS stacks delegate default routing preferences and empty-AID commits to `com.tms.nfc.TmsNfcService`
 * and `com.tms.nfc.TmsDeviceHost`. All hooks below intercept routing purely in memory when an HCE target
 * is active, without mutating `SharedPreferences`, so restoring native eSE behavior remains lossless.
 */
internal class Miui14TmsChipHooks(
    private val module: XposedModule,
    private val isBypassed: () -> Boolean
) {
    @Volatile
    private var updateRoutingTableMethod: Method? = null

    fun install(classLoader: ClassLoader, listener: NfcEventListener) {
        val tmsServiceClass = try {
            classLoader.loadClass(CLASS_TMS_NFC_SERVICE)
        } catch (_: ClassNotFoundException) {
            module.log(Log.INFO, MiPayHceModule.TAG, "MIUI 14 TMS stack not present in NFC process; skipping TMS hooks")
            return
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to load TmsNfcService", t)
            return
        }

        updateRoutingTableMethod = tmsServiceClass.declaredMethods.firstOrNull { m ->
            m.name == "updateRoutingTable" && m.parameterTypes.isEmpty()
        }?.apply { isAccessible = true }

        var hookedCount = 0

        // 1. Intercept TmsNfcService.setUserDefaultRoutesPref() -> push all 6 routes to HOST (0x00)
        tmsServiceClass.declaredMethods.firstOrNull { m ->
            m.name == "setUserDefaultRoutesPref" && m.parameterTypes.isEmpty()
        }?.let { m ->
            module.hook(m).intercept { chain ->
                if (!isBypassed() && listener.getActiveTarget() != null) {
                    if (applyHostRoutesToTmsService(chain.thisObject)) {
                        return@intercept null
                    }
                }
                chain.proceed()
            }
            hookedCount++
        }

        // 2. Intercept TmsNfcService.getDefaultRoute() and getDefaultRoute(String) -> ROUTE_HOST (0)
        tmsServiceClass.declaredMethods.filter { m ->
            m.name == "getDefaultRoute" &&
                (m.parameterTypes.isEmpty() || (m.parameterTypes.size == 1 && m.parameterTypes[0] == String::class.java))
        }.forEach { m ->
            module.hook(m).intercept { chain ->
                if (!isBypassed() && listener.getActiveTarget() != null) {
                    return@intercept AospNfcRoutingConstants.ROUTE_HOST
                }
                chain.proceed()
            }
            hookedCount++
        }

        // 3. Intercept TmsNfcService.handleCommitRouting() -> route empty AID to HOST with full power state (0x39)
        tmsServiceClass.declaredMethods.firstOrNull { m ->
            m.name == "handleCommitRouting" && m.parameterTypes.isEmpty()
        }?.let { m ->
            module.hook(m).intercept { chain ->
                if (!isBypassed() && listener.getActiveTarget() != null) {
                    if (applyHostEmptyAidRoute(chain.thisObject)) {
                        return@intercept null
                    }
                }
                chain.proceed()
            }
            hookedCount++
        }

        // 4. Prevent AidRoutingManager.configureRouting() from overwriting persisted default_aid_route pref
        tmsServiceClass.declaredMethods.firstOrNull { m ->
            m.name == "setAidRouteToPrefs" &&
                m.parameterTypes.size == 1 &&
                m.parameterTypes[0] == Int::class.javaPrimitiveType
        }?.let { m ->
            module.hook(m).intercept { chain ->
                if (!isBypassed() && listener.getActiveTarget() != null) {
                    return@intercept null
                }
                chain.proceed()
            }
            hookedCount++
        }

        module.log(Log.INFO, MiPayHceModule.TAG, "Installed MIUI 14 TMS chip hooks (count=$hookedCount)")
    }

    fun isTmsChip(nfcService: Any?): Boolean {
        if (nfcService == null) return false
        return (ReflectUtils.getField(nfcService, "mIsTmsChip") as? Boolean) == true
    }

    fun applyHostRoutes(nfcService: Any?): Boolean {
        val instance = nfcService ?: return false
        val tmsNfcService = ReflectUtils.getField(instance, "mTmsNfcService") ?: return false
        return applyHostRoutesToTmsService(tmsNfcService)
    }

    fun rebuildTmsRouting(nfcService: Any): Boolean {
        val tmsNfcService = ReflectUtils.getField(nfcService, "mTmsNfcService") ?: return false
        val method = updateRoutingTableMethod ?: tmsNfcService.javaClass.declaredMethods.firstOrNull { m ->
            m.name == "updateRoutingTable" && m.parameterTypes.isEmpty()
        }?.apply {
            isAccessible = true
            updateRoutingTableMethod = this
        } ?: return false
        return try {
            method.invoke(tmsNfcService)
            true
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "TmsNfcService.updateRoutingTable() failed", t)
            false
        }
    }

    private fun applyHostRoutesToTmsService(tmsNfcService: Any?): Boolean {
        val tms = tmsNfcService ?: return false
        return try {
            val tmsDeviceHost = ReflectUtils.getField(tms, "mTmsDeviceHost") ?: return false
            val setPref = tmsDeviceHost.javaClass.methods.firstOrNull { m ->
                m.name == "setUserDefaultRoutesPref" &&
                    m.parameterTypes.size == 6 &&
                    m.parameterTypes.all { it == Int::class.javaPrimitiveType }
            } ?: return false

            val host = AospNfcRoutingConstants.ROUTE_HOST
            // mifare, isoDep, felica, abTech, sc, aid -> all HOST (0x00)
            setPref.invoke(tmsDeviceHost, host, host, host, host, host, host)
            module.log(Log.INFO, MiPayHceModule.TAG, "Applied MIUI 14 TMS HOST default routes (all=0x00)")
            true
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to apply TMS HOST default routes", t)
            false
        }
    }

    private fun applyHostEmptyAidRoute(tmsNfcService: Any?): Boolean {
        val tms = tmsNfcService ?: return false
        return try {
            val deviceHost = ReflectUtils.getField(tms, "mDeviceHost")
            val tmsDeviceHost = ReflectUtils.getField(tms, "mTmsDeviceHost") ?: return false

            if (deviceHost != null) {
                deviceHost.javaClass.methods.firstOrNull { m ->
                    m.name == "unrouteAid" &&
                        m.parameterTypes.size == 1 &&
                        m.parameterTypes[0] == ByteArray::class.java
                }?.invoke(deviceHost, ByteArray(0))
            }

            val setEmptyAid = tmsDeviceHost.javaClass.methods.firstOrNull { m ->
                m.name == "setEmptyAidRoute" &&
                    m.parameterTypes.size == 2 &&
                    m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType
            } ?: return false

            setEmptyAid.invoke(
                tmsDeviceHost,
                AospNfcRoutingConstants.ROUTE_HOST,
                AospNfcRoutingConstants.POWER_STATE_HOST_ALL
            )
            true
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to apply TMS HOST empty-AID route", t)
            false
        }
    }

    companion object {
        private const val CLASS_TMS_NFC_SERVICE = "com.tms.nfc.TmsNfcService"
    }
}
