package com.akinachan.mipayhce.xposed.adapter.hyperos.resolve

import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_FENCE_MAP_CLASS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_FENCE_MAP_LOAD
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_GEO_CLIENT_CLASS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_GEO_CLIENT_GET_INSTANCE
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_GEO_CLIENT_REMOVE_BY_AID
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_PREF_GET_RF_DATA
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_PREF_GET_STRING
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_PREF_REMOVE_KEY
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_PREF_SAVE_RF_DATA
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_PREF_UTIL_CLASS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_CARD_INFO
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_CONTEXT
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_RF_CARD_CACHE_DATA
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_STRING
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.formatMethod
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.resolveClass
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.resolveMethod
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Modifier

internal object HyperOsOrphanResolver {

    fun scan(bridge: DexKitBridge, out: MutableMap<String, String>, module: XposedModule) {
        val fenceMap = runCatching {
            bridge.findClass {
                searchPackages = listOf("com.miui.tsmclient.geofence")
                matcher {
                    usingStrings("FenceMap PREF_KEY_FENCES:", "key_fences")
                }
            }.firstOrNull()
        }.getOrNull()

        if (fenceMap != null) {
            out[K_FENCE_MAP_CLASS] = fenceMap.name
            fenceMap.methods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT) &&
                    m.returnTypeName == fenceMap.name
            }?.let { out[K_FENCE_MAP_LOAD] = formatMethod(it) }
        }

        val geoClient = runCatching {
            bridge.findClass {
                searchPackages = listOf("com.miui.tsmclient.geofence")
                matcher {
                    usingStrings(
                        "Geo fencingClient getFenceMap mLoaded:",
                        "Geo fence client is not loaded correctly."
                    )
                }
            }.firstOrNull()
        }.getOrNull()

        if (geoClient != null) {
            out[K_GEO_CLIENT_CLASS] = geoClient.name
            geoClient.methods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.paramCount == 0 &&
                    m.returnTypeName == geoClient.name
            }?.let { out[K_GEO_CLIENT_GET_INSTANCE] = formatMethod(it) }

            geoClient.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_STRING) &&
                    m.returnTypeName == "void"
            }?.let { out[K_GEO_CLIENT_REMOVE_BY_AID] = formatMethod(it) }
        }

        val prefUtil = runCatching {
            bridge.findClass {
                searchPackages = listOf("com.miui.tsmclient.util")
                matcher {
                    usingStrings(
                        "pref_com_miui_tsmclient",
                        "key_rf_default_card_aid",
                        "key_landscape_rf_default_card_info"
                    )
                }
            }.firstOrNull()
        }.getOrNull()

        if (prefUtil != null) {
            out[K_PREF_UTIL_CLASS] = prefUtil.name
            prefUtil.methods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT, "boolean") &&
                    m.returnTypeName == T_RF_CARD_CACHE_DATA
            }?.let { out[K_PREF_GET_RF_DATA] = formatMethod(it) }

            prefUtil.methods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT, T_CARD_INFO, "boolean") &&
                    m.returnTypeName == "void"
            }?.let { out[K_PREF_SAVE_RF_DATA] = formatMethod(it) }

            prefUtil.methods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT, T_STRING, T_STRING) &&
                    m.returnTypeName == T_STRING
            }?.let { out[K_PREF_GET_STRING] = formatMethod(it) }

            // Prefer commit-based remove(Context, String)->boolean; fallback to apply-based remove(Context, String)->void
            val removeMethod = prefUtil.methods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT, T_STRING) &&
                    m.returnTypeName == "boolean" &&
                    m.invokes.any { inv ->
                        inv.className == "android.content.SharedPreferences\$Editor" &&
                            inv.methodName == "remove"
                    }
            } ?: prefUtil.methods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT, T_STRING) &&
                    m.returnTypeName == "void" &&
                    m.invokes.any { inv ->
                        inv.className == "android.content.SharedPreferences\$Editor" &&
                            inv.methodName == "remove"
                    }
            }
            removeMethod?.let { out[K_PREF_REMOVE_KEY] = formatMethod(it) }
        } else {
            module.log(Log.WARN, MiPayHceModule.TAG, "DexKit: PrefUtils class not found")
        }
    }

    fun hydrate(
        classLoader: ClassLoader,
        map: Map<String, String>
    ): HyperOsWalletSchema.OrphanSymbols {
        val fenceMapClass = resolveClass(classLoader, map[K_FENCE_MAP_CLASS])
        val fenceMapField = fenceMapClass?.let { cls ->
            ReflectionMatcher.findFieldByType(cls, Map::class.java, isStatic = false)
        }
        val geoClientClass = resolveClass(classLoader, map[K_GEO_CLIENT_CLASS])
        val prefUtilClass = resolveClass(classLoader, map[K_PREF_UTIL_CLASS])

        return HyperOsWalletSchema.OrphanSymbols(
            fenceMapClass = fenceMapClass,
            fenceMapLoad = resolveMethod(classLoader, map[K_FENCE_MAP_LOAD]),
            fenceMapField = fenceMapField,
            geofencingClientClass = geoClientClass,
            geofencingClientGetInstance = resolveMethod(classLoader, map[K_GEO_CLIENT_GET_INSTANCE]),
            geofencingClientRemoveByAid = resolveMethod(classLoader, map[K_GEO_CLIENT_REMOVE_BY_AID]),
            prefUtilClass = prefUtilClass,
            prefGetRfData = resolveMethod(classLoader, map[K_PREF_GET_RF_DATA]),
            prefSaveRfData = resolveMethod(classLoader, map[K_PREF_SAVE_RF_DATA]),
            prefGetString = resolveMethod(classLoader, map[K_PREF_GET_STRING]),
            prefRemoveKey = resolveMethod(classLoader, map[K_PREF_REMOVE_KEY])
        )
    }
}
