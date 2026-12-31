package com.akinachan.mipayhce.xposed.adapter.miui14.resolve

import android.content.Context
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.dexkit.DexSymbolCache
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Modifier

internal object Miui14OrphanResolver {

    const val KEY_FENCE_MAP_CLASS = "orphan.fenceMap.class"
    const val KEY_GEOFENCING_CLIENT_CLASS = "orphan.geofencingClient.class"
    const val KEY_PREF_UTILS_CLASS = "orphan.prefUtils.class"
    const val KEY_PREF_UTILS_REMOVE_KEY = "orphan.prefUtils.removeKey"

    private const val PKG_GEOFENCE = "com.miui.tsmclient.geofence"
    private const val PKG_UTIL = "com.miui.tsmclient.util"
    private const val CLASS_CARD_INFO = "com.miui.tsmclient.entity.CardInfo"
    private const val CLASS_RF_CARD_CACHE_DATA = "com.miui.tsmclient.entity.RfCardCacheData"

    fun scanWithDexKit(
        bridge: DexKitBridge,
        out: MutableMap<String, String>,
        module: XposedModule
    ) {
        try {
            val fenceMap = bridge.findClass {
                searchPackages(PKG_GEOFENCE)
                matcher { usingStrings("FenceMap PREF_KEY_FENCES:") }
            }.firstOrNull() ?: bridge.findClass {
                searchPackages(PKG_GEOFENCE)
                matcher { usingStrings("key_fences", "geo_fence_count") }
            }.firstOrNull()
            if (fenceMap != null) {
                out[KEY_FENCE_MAP_CLASS] = fenceMap.name
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 DexKit: FenceMap scan failed", t)
        }

        try {
            val geoClient = bridge.findClass {
                searchPackages(PKG_GEOFENCE)
                matcher { usingStrings("Geo fencingClient startLoadAsync") }
            }.firstOrNull() ?: bridge.findClass {
                searchPackages(PKG_GEOFENCE)
                matcher { usingStrings("deleting geo failed") }
            }.firstOrNull()
            if (geoClient != null) {
                out[KEY_GEOFENCING_CLIENT_CLASS] = geoClient.name
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 DexKit: GeofencingClient scan failed", t)
        }

        try {
            val prefUtils = bridge.findClass {
                searchPackages(PKG_UTIL)
                matcher { usingStrings("pref_com_miui_tsmclient", "key_rf_default_card_aid") }
            }.firstOrNull()
            if (prefUtils != null) {
                out[KEY_PREF_UTILS_CLASS] = prefUtils.name

                val removeKey = bridge.findMethod {
                    matcher {
                        declaredClass = prefUtils.name
                        modifiers = Modifier.STATIC
                        paramTypes("android.content.Context", "java.lang.String")
                        addInvoke {
                            declaredClass = "android.content.SharedPreferences\$Editor"
                            name = "remove"
                        }
                    }
                }.firstOrNull { it.returnTypeName == "boolean" } ?: bridge.findMethod {
                    matcher {
                        declaredClass = prefUtils.name
                        modifiers = Modifier.STATIC
                        paramTypes("android.content.Context", "java.lang.String")
                        addInvoke {
                            declaredClass = "android.content.SharedPreferences\$Editor"
                            name = "remove"
                        }
                    }
                }.firstOrNull()

                if (removeKey != null) {
                    out[KEY_PREF_UTILS_REMOVE_KEY] = DexSymbolCache.formatMethodDescriptor(
                        removeKey.className,
                        removeKey.name,
                        removeKey.methodSign
                    )
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 DexKit: PrefUtils scan failed", t)
        }
    }

    fun hydrate(
        classLoader: ClassLoader,
        map: Map<String, String>,
        module: XposedModule
    ): Miui14OrphanSymbols {
        val cardInfoClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_CARD_INFO)
        val rfCacheDataClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_RF_CARD_CACHE_DATA)

        val fenceMapClass = map[KEY_FENCE_MAP_CLASS]?.let { DexSymbolCache.resolveClass(classLoader, it) }
        val fenceMapLoad = fenceMapClass?.let { cls ->
            ReflectionMatcher.findMethodBySignature(
                clazz = cls,
                returnType = cls,
                paramTypes = listOf(Context::class.java),
                exactReturn = true,
                exactParams = true,
                isStatic = true,
                includeSuperclasses = false
            )
        }
        val fenceMapField = fenceMapClass?.let { cls ->
            ReflectionMatcher.findFieldByType(
                clazz = cls,
                fieldType = Map::class.java,
                exact = false,
                isStatic = false,
                includeSuperclasses = false
            )
        }

        val geofencingClientClass = map[KEY_GEOFENCING_CLIENT_CLASS]?.let { DexSymbolCache.resolveClass(classLoader, it) }
        val geofencingClientGetInstance = geofencingClientClass?.let { cls ->
            ReflectionMatcher.findMethodBySignature(
                clazz = cls,
                returnType = cls,
                paramTypes = emptyList(),
                exactReturn = true,
                exactParams = true,
                isStatic = true,
                includeSuperclasses = false
            )
        }
        val geofencingClientRemoveByAid = geofencingClientClass?.let { cls ->
            ReflectionMatcher.findMethodBySignature(
                clazz = cls,
                returnType = Void.TYPE,
                paramTypes = listOf(String::class.java),
                exactReturn = true,
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            )
        }

        val prefUtilsClass = map[KEY_PREF_UTILS_CLASS]?.let { DexSymbolCache.resolveClass(classLoader, it) }
        val prefUtilsGetRfData = if (prefUtilsClass != null && rfCacheDataClass != null) {
            ReflectionMatcher.findMethodBySignature(
                clazz = prefUtilsClass,
                returnType = rfCacheDataClass,
                paramTypes = listOf(Context::class.java, Boolean::class.javaPrimitiveType!!),
                exactReturn = true,
                exactParams = true,
                isStatic = true,
                includeSuperclasses = false
            )
        } else {
            null
        }
        val prefUtilsSaveRfData = if (prefUtilsClass != null && cardInfoClass != null) {
            ReflectionMatcher.findMethodBySignature(
                clazz = prefUtilsClass,
                returnType = Void.TYPE,
                paramTypes = listOf(Context::class.java, cardInfoClass, Boolean::class.javaPrimitiveType!!),
                exactReturn = true,
                exactParams = true,
                isStatic = true,
                includeSuperclasses = false
            )
        } else {
            null
        }
        val prefUtilsGetString = prefUtilsClass?.let { cls ->
            ReflectionMatcher.findMethodBySignature(
                clazz = cls,
                returnType = String::class.java,
                paramTypes = listOf(Context::class.java, String::class.java, String::class.java),
                exactReturn = true,
                exactParams = true,
                isStatic = true,
                includeSuperclasses = false
            )
        }
        val prefUtilsRemoveKey = map[KEY_PREF_UTILS_REMOVE_KEY]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
            ?: prefUtilsClass?.let { cls ->
                ReflectionMatcher.findMethodBySignature(
                    clazz = cls,
                    returnType = Void.TYPE,
                    paramTypes = listOf(Context::class.java, String::class.java),
                    exactReturn = true,
                    exactParams = true,
                    isStatic = true,
                    includeSuperclasses = false
                )
            }

        if (prefUtilsClass == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 OrphanSymbols: PrefUtils not resolved")
        }

        return Miui14OrphanSymbols(
            fenceMapClass = fenceMapClass,
            fenceMapLoad = fenceMapLoad,
            fenceMapField = fenceMapField,
            geofencingClientClass = geofencingClientClass,
            geofencingClientGetInstance = geofencingClientGetInstance,
            geofencingClientRemoveByAid = geofencingClientRemoveByAid,
            prefUtilsClass = prefUtilsClass,
            prefUtilsGetRfData = prefUtilsGetRfData,
            prefUtilsSaveRfData = prefUtilsSaveRfData,
            prefUtilsGetString = prefUtilsGetString,
            prefUtilsRemoveKey = prefUtilsRemoveKey
        )
    }
}
