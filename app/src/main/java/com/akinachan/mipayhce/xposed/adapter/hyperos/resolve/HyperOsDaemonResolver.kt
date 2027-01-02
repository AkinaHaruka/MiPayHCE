package com.akinachan.mipayhce.xposed.adapter.hyperos.resolve

import android.content.Context
import android.os.Bundle
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.CLASS_DAEMON_SERVICE
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.CLASS_NFC_EVENT_MONITOR_SERVICE
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_ACTIVATE_RECORD_CLASS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_ACTIVATE_RECORD_CLEAR
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_ACTIVATE_RECORD_GET_AID
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_ACTIVATE_RECORD_GET_INSTANCE
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_ACTIVATE_RECORD_SAVE
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_DAEMON_ACTIVATE_CARD
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_DAEMON_ACTIVATE_INTENT
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_DAEMON_BINDER_CLASS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_DAEMON_DEACTIVATE_BY_AID
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_DAEMON_DEACTIVATE_CURRENT
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_DAEMON_INIT_SE_CARDS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_DAEMON_SERVICE_INIT_SE_CARDS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_NFC_MONITOR_HAS_CARD
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_BUNDLE
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_CARD_INFO
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_CONTEXT
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_INTENT
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_STRING
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.formatMethod
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.resolveClass
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.resolveMethod
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.ClassData
import org.luckypray.dexkit.result.MethodData
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier

internal object HyperOsDaemonResolver {

    fun scan(bridge: DexKitBridge, out: MutableMap<String, String>, module: XposedModule) {
        val activateRecord = runCatching {
            bridge.findClass {
                searchPackages = listOf("com.miui.tsmclient.service")
                matcher {
                    usingStrings("TSM_CARD_ACTIVATE_RECORD", "ActivateRecord(aid=")
                }
            }.firstOrNull()
        }.getOrNull()

        val daemonBinder = runCatching {
            bridge.findClass {
                searchPackages = listOf("com.miui.tsmclient.service")
                matcher {
                    usingStrings("InternalDaemonService initSeCards called", "InternalDaemonService activateCard called")
                }
            }.firstOrNull()
        }.getOrNull()

        if (activateRecord != null) {
            out[K_ACTIVATE_RECORD_CLASS] = activateRecord.name
            activateRecord.methods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT) &&
                    m.returnTypeName == activateRecord.name
            }?.let { out[K_ACTIVATE_RECORD_GET_INSTANCE] = formatMethod(it) }

            activateRecord.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_STRING, T_STRING, "long") &&
                    m.returnTypeName == "void"
            }?.let { out[K_ACTIVATE_RECORD_SAVE] = formatMethod(it) }

            activateRecord.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.isMethod &&
                    m.paramCount == 0 &&
                    m.returnTypeName == "void"
            }?.let { out[K_ACTIVATE_RECORD_CLEAR] = formatMethod(it) }

            resolveActivateRecordGetAid(activateRecord, daemonBinder)?.let {
                out[K_ACTIVATE_RECORD_GET_AID] = formatMethod(it)
            }
        } else {
            module.log(Log.WARN, MiPayHceModule.TAG, "DexKit: ActivateRecord class not found")
        }

        if (daemonBinder != null) {
            out[K_DAEMON_BINDER_CLASS] = daemonBinder.name

            daemonBinder.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CARD_INFO, "long", "boolean") &&
                    m.returnTypeName == "boolean"
            }?.let { out[K_DAEMON_ACTIVATE_CARD] = formatMethod(it) }

            (daemonBinder.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_INTENT) &&
                    m.returnTypeName == "boolean" &&
                    m.usingStrings.any { s -> s.contains("InternalDaemonService activateCard called") }
            } ?: daemonBinder.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_INTENT) &&
                    m.returnTypeName == "boolean"
            })?.let { out[K_DAEMON_ACTIVATE_INTENT] = formatMethod(it) }

            daemonBinder.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_INTENT) &&
                    m.returnTypeName == "void" &&
                    m.usingStrings.any { s -> s.contains("InternalDaemonService initSeCards called") }
            }?.let { out[K_DAEMON_INIT_SE_CARDS] = formatMethod(it) }

            daemonBinder.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT, "boolean") &&
                    m.returnTypeName == "boolean"
            }?.let { out[K_DAEMON_DEACTIVATE_CURRENT] = formatMethod(it) }

            daemonBinder.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT, T_STRING) &&
                    m.returnTypeName == "boolean"
            }?.let { out[K_DAEMON_DEACTIVATE_BY_AID] = formatMethod(it) }
        } else {
            module.log(Log.WARN, MiPayHceModule.TAG, "DexKit: InternalDaemonService binder class not found")
        }

        runCatching {
            bridge.findMethod {
                searchPackages = listOf("com.miui.tsmclient.service")
                matcher {
                    declaredClass = CLASS_NFC_EVENT_MONITOR_SERVICE
                    paramCount = 0
                    returnType = "boolean"
                    usingStrings("key_bank_card_in_ese", "key_trans_card_in_ese")
                }
            }.firstOrNull()
        }.getOrNull()?.let { out[K_NFC_MONITOR_HAS_CARD] = formatMethod(it) }

        runCatching {
            bridge.findMethod {
                searchPackages = listOf("com.miui.tsmclient.service")
                matcher {
                    declaredClass = CLASS_DAEMON_SERVICE
                    modifiers = Modifier.STATIC
                    paramTypes(T_CONTEXT, T_BUNDLE)
                    returnType = "void"
                    usingStrings("com.miui.tsmclient.action.INIT_SE_CARDS")
                }
            }.firstOrNull()
        }.getOrNull()?.let { out[K_DAEMON_SERVICE_INIT_SE_CARDS] = formatMethod(it) }
    }

    fun hydrate(
        classLoader: ClassLoader,
        map: Map<String, String>
    ): HyperOsWalletSchema.DaemonSymbols {
        val activateRecordClass = resolveClass(classLoader, map[K_ACTIVATE_RECORD_CLASS])
        val daemonBinderClass = resolveClass(classLoader, map[K_DAEMON_BINDER_CLASS])
        val binderContextField = daemonBinderClass?.let { cls ->
            ReflectionMatcher.findFieldByType(cls, WeakReference::class.java, isStatic = false)
        }
        val cardInfoClass = ReflectionMatcher.loadClassOrNull(classLoader, T_CARD_INFO)

        val activateCard = resolveMethod(classLoader, map[K_DAEMON_ACTIVATE_CARD])
            ?: if (daemonBinderClass != null && cardInfoClass != null) {
                ReflectionMatcher.findMethodBySignature(
                    clazz = daemonBinderClass,
                    returnType = Boolean::class.javaPrimitiveType,
                    paramTypes = listOf(cardInfoClass, Long::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!),
                    exactReturn = true,
                    exactParams = true,
                    isStatic = false,
                    includeSuperclasses = false
                )
            } else {
                null
            }

        val deactivateCurrent = resolveMethod(classLoader, map[K_DAEMON_DEACTIVATE_CURRENT])
            ?: daemonBinderClass?.let {
                ReflectionMatcher.findMethodBySignature(
                    clazz = it,
                    returnType = Boolean::class.javaPrimitiveType,
                    paramTypes = listOf(Context::class.java, Boolean::class.javaPrimitiveType!!),
                    exactReturn = true,
                    exactParams = true,
                    isStatic = false,
                    includeSuperclasses = false
                )
            }

        val deactivateByAid = resolveMethod(classLoader, map[K_DAEMON_DEACTIVATE_BY_AID])
            ?: daemonBinderClass?.let {
                ReflectionMatcher.findMethodBySignature(
                    clazz = it,
                    returnType = Boolean::class.javaPrimitiveType,
                    paramTypes = listOf(Context::class.java, String::class.java),
                    exactReturn = true,
                    exactParams = true,
                    isStatic = false,
                    includeSuperclasses = false
                )
            }

        val nfcMonitorHasCard = resolveMethod(classLoader, map[K_NFC_MONITOR_HAS_CARD])
            ?: ReflectionMatcher.loadClassOrNull(classLoader, CLASS_NFC_EVENT_MONITOR_SERVICE)?.let { cls ->
                ReflectionMatcher.findMethodBySignature(
                    clazz = cls,
                    returnType = Boolean::class.javaPrimitiveType,
                    paramTypes = emptyList(),
                    exactReturn = true,
                    exactParams = true,
                    isStatic = false,
                    includeSuperclasses = false
                )
            }

        val daemonServiceInit = resolveMethod(classLoader, map[K_DAEMON_SERVICE_INIT_SE_CARDS])
            ?: ReflectionMatcher.loadClassOrNull(classLoader, CLASS_DAEMON_SERVICE)?.let { cls ->
                ReflectionMatcher.findMethodBySignature(
                    clazz = cls,
                    returnType = Void.TYPE,
                    paramTypes = listOf(Context::class.java, Bundle::class.java),
                    exactReturn = true,
                    exactParams = true,
                    isStatic = true,
                    includeSuperclasses = false
                )
            }

        return HyperOsWalletSchema.DaemonSymbols(
            activateRecordClass = activateRecordClass,
            activateRecordGetInstance = resolveMethod(classLoader, map[K_ACTIVATE_RECORD_GET_INSTANCE]),
            activateRecordGetAid = resolveMethod(classLoader, map[K_ACTIVATE_RECORD_GET_AID]),
            activateRecordSave = resolveMethod(classLoader, map[K_ACTIVATE_RECORD_SAVE]),
            activateRecordClear = resolveMethod(classLoader, map[K_ACTIVATE_RECORD_CLEAR]),
            daemonBinderClass = daemonBinderClass,
            daemonBinderContextField = binderContextField,
            daemonActivateCard = activateCard,
            daemonActivateIntent = resolveMethod(classLoader, map[K_DAEMON_ACTIVATE_INTENT]),
            daemonInitSeCards = resolveMethod(classLoader, map[K_DAEMON_INIT_SE_CARDS]),
            daemonDeactivateCurrent = deactivateCurrent,
            daemonDeactivateByAid = deactivateByAid,
            nfcEventMonitorHasCard = nfcMonitorHasCard,
            daemonServiceInitSeCards = daemonServiceInit
        )
    }

    private fun resolveActivateRecordGetAid(
        activateRecord: ClassData,
        daemonBinder: ClassData?
    ): MethodData? {
        val stringGetters = activateRecord.methods.filter { m ->
            !Modifier.isStatic(m.modifiers) &&
                m.isMethod &&
                m.paramCount == 0 &&
                m.returnTypeName == T_STRING &&
                m.methodName != "toString"
        }
        if (stringGetters.size == 1) return stringGetters.first()

        // Anchor 1: InternalDaemonService binder's un-obfuscated shutdown() calls ActivateRecord.getAid()
        val shutdownMethod = daemonBinder?.methods?.firstOrNull { it.methodName == "shutdown" }
        if (shutdownMethod != null) {
            val calledByShutdown = shutdownMethod.invokes.firstOrNull { inv ->
                inv.className == activateRecord.name &&
                    inv.paramCount == 0 &&
                    inv.returnTypeName == T_STRING
            }
            if (calledByShutdown != null) return calledByShutdown
        }

        // Anchor 2: ActivateRecord.matchesAid(String) -> boolean reads the same String field as getAid()
        val matchAidMethod = activateRecord.methods.firstOrNull { m ->
            !Modifier.isStatic(m.modifiers) &&
                m.paramTypeNames == listOf(T_STRING) &&
                m.returnTypeName == "boolean"
        }
        val aidFieldName = matchAidMethod?.usingFields
            ?.firstOrNull { it.field.className == activateRecord.name && it.field.typeName == T_STRING }
            ?.field?.fieldName
        if (aidFieldName != null) {
            stringGetters.firstOrNull { getter ->
                getter.usingFields.any {
                    it.field.className == activateRecord.name && it.field.fieldName == aidFieldName
                }
            }?.let { return it }
        }

        return stringGetters.firstOrNull()
    }
}
