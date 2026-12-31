package com.akinachan.mipayhce.xposed.adapter.miui14.resolve

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.dexkit.DexSymbolCache
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier

internal object Miui14DaemonResolver {

    const val KEY_ACTIVATE_RECORD_AID_FIELD = "daemon.activateRecord.aidField"
    const val KEY_ACTIVATE_RECORD_GET_AID = "daemon.activateRecord.getAid"
    const val KEY_BINDER_ACTIVATE_INTENT = "daemon.binder.activateIntent"
    const val KEY_BINDER_INIT_SE_CARDS = "daemon.binder.initSeCards"
    const val KEY_DAEMON_INIT_SE_CARDS_BUNDLE = "daemon.service.initSeCardsBundle"
    const val KEY_NFC_MONITOR_HAS_CARD = "daemon.nfcMonitor.hasCard"

    private const val CLASS_INTERNAL_DAEMON = "com.miui.tsmclient.service.InternalDaemonService"
    private const val CLASS_DAEMON_SERVICE = "com.miui.tsmclient.service.DaemonService"
    private const val CLASS_NFC_MONITOR = "com.miui.tsmclient.service.NfcEventMonitorService"
    private const val CLASS_CARD_INFO = "com.miui.tsmclient.entity.CardInfo"

    fun scanWithDexKit(
        bridge: DexKitBridge,
        classLoader: ClassLoader,
        out: MutableMap<String, String>,
        module: XposedModule
    ) {
        val internalDaemonClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_INTERNAL_DAEMON)
        val activateRecordClass = internalDaemonClass?.let(::findActivateRecordClass)
        val binderClass = internalDaemonClass?.let(::findBinderClass)

        if (activateRecordClass != null) {
            try {
                // Find the (String) -> boolean matchesAid method; its read String field is the AID field
                val checkAidMethod = bridge.findMethod {
                    matcher {
                        declaredClass = activateRecordClass.name
                        returnType = "boolean"
                        paramTypes("java.lang.String")
                    }
                }.firstOrNull()

                val aidFieldData = checkAidMethod?.usingFields
                    ?.filter { it.usingType.isRead() }
                    ?.map { it.field }
                    ?.firstOrNull { it.declaredClassName == activateRecordClass.name && it.typeName == "java.lang.String" }

                if (aidFieldData != null) {
                    out[KEY_ACTIVATE_RECORD_AID_FIELD] = DexSymbolCache.formatFieldDescriptor(
                        aidFieldData.declaredClassName,
                        aidFieldData.name,
                        aidFieldData.typeSign
                    )
                    // Find the () -> String getter that reads that exact AID field
                    val getAidMethod = bridge.findMethod {
                        matcher {
                            declaredClass = activateRecordClass.name
                            returnType = "java.lang.String"
                            paramCount = 0
                        }
                    }.firstOrNull { m ->
                        m.name != "toString" &&
                            m.usingFields.any { f ->
                                f.field.declaredClassName == aidFieldData.declaredClassName &&
                                    f.field.name == aidFieldData.name
                            }
                    }
                    if (getAidMethod != null) {
                        out[KEY_ACTIVATE_RECORD_GET_AID] = DexSymbolCache.formatMethodDescriptor(
                            getAidMethod.className,
                            getAidMethod.name,
                            getAidMethod.methodSign
                        )
                    }
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 DexKit: ActivateRecord scan failed", t)
            }
        }

        if (binderClass != null) {
            try {
                val activateIntent = bridge.findMethod {
                    matcher {
                        declaredClass = binderClass.name
                        returnType = "boolean"
                        paramTypes("android.content.Intent")
                        usingStrings("InternalDaemonService activateCard called")
                    }
                }.firstOrNull()
                if (activateIntent != null) {
                    out[KEY_BINDER_ACTIVATE_INTENT] = DexSymbolCache.formatMethodDescriptor(
                        activateIntent.className,
                        activateIntent.name,
                        activateIntent.methodSign
                    )
                }

                val initSeCards = bridge.findMethod {
                    matcher {
                        declaredClass = binderClass.name
                        returnType = "void"
                        paramTypes("android.content.Intent")
                        usingStrings("InternalDaemonService initSeCards called")
                    }
                }.firstOrNull()
                if (initSeCards != null) {
                    out[KEY_BINDER_INIT_SE_CARDS] = DexSymbolCache.formatMethodDescriptor(
                        initSeCards.className,
                        initSeCards.name,
                        initSeCards.methodSign
                    )
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 DexKit: InternalDaemonService binder scan failed", t)
            }
        }

        try {
            val initSeBundle = bridge.findMethod {
                matcher {
                    declaredClass = CLASS_DAEMON_SERVICE
                    modifiers = Modifier.STATIC
                    returnType = "void"
                    paramTypes("android.content.Context", "android.os.Bundle")
                    usingStrings("com.miui.tsmclient.action.INIT_SE_CARDS")
                }
            }.firstOrNull()
            if (initSeBundle != null) {
                out[KEY_DAEMON_INIT_SE_CARDS_BUNDLE] = DexSymbolCache.formatMethodDescriptor(
                    initSeBundle.className,
                    initSeBundle.name,
                    initSeBundle.methodSign
                )
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 DexKit: DaemonService.initSeCards scan failed", t)
        }

        try {
            val hasCard = bridge.findMethod {
                matcher {
                    declaredClass = CLASS_NFC_MONITOR
                    returnType = "boolean"
                    paramCount = 0
                    usingStrings("there are cards in ese: ")
                }
            }.firstOrNull() ?: bridge.findMethod {
                matcher {
                    declaredClass = CLASS_NFC_MONITOR
                    returnType = "boolean"
                    paramCount = 0
                    usingStrings("key_bank_card_in_ese", "key_trans_card_in_ese")
                }
            }.firstOrNull()
            if (hasCard != null) {
                out[KEY_NFC_MONITOR_HAS_CARD] = DexSymbolCache.formatMethodDescriptor(
                    hasCard.className,
                    hasCard.name,
                    hasCard.methodSign
                )
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 DexKit: NfcEventMonitorService scan failed", t)
        }
    }

    fun hydrate(
        classLoader: ClassLoader,
        map: Map<String, String>,
        module: XposedModule
    ): Miui14DaemonSymbols {
        val internalDaemonClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_INTERNAL_DAEMON)
        val cardInfoClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_CARD_INFO)

        val activateRecordClass = internalDaemonClass?.let(::findActivateRecordClass)
        val activateRecordGetInstance = activateRecordClass?.let { cls ->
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
        val activateRecordSave = activateRecordClass?.let { cls ->
            ReflectionMatcher.findMethodBySignature(
                clazz = cls,
                returnType = Void.TYPE,
                paramTypes = listOf(String::class.java, String::class.java, Long::class.javaPrimitiveType!!),
                exactReturn = true,
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            )
        }
        val activateRecordClear = activateRecordClass?.let { cls ->
            ReflectionMatcher.findMethodBySignature(
                clazz = cls,
                returnType = Void.TYPE,
                paramTypes = emptyList(),
                exactReturn = true,
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            )
        }
        val activateRecordAidField = map[KEY_ACTIVATE_RECORD_AID_FIELD]
            ?.let { DexSymbolCache.resolveField(classLoader, it, includeSuperclasses = false) }
        val activateRecordGetAid = map[KEY_ACTIVATE_RECORD_GET_AID]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }

        val binderClass = internalDaemonClass?.let(::findBinderClass)
        val binderActivateCard = if (binderClass != null && cardInfoClass != null) {
            ReflectionMatcher.findMethodBySignature(
                clazz = binderClass,
                returnType = Boolean::class.javaPrimitiveType,
                paramTypes = listOf(
                    cardInfoClass,
                    Long::class.javaPrimitiveType!!,
                    Boolean::class.javaPrimitiveType!!
                ),
                exactReturn = true,
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            )
        } else {
            null
        }

        val binderActivateCardIntent = map[KEY_BINDER_ACTIVATE_INTENT]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
            ?: binderClass?.let { cls ->
                ReflectionMatcher.findMethodBySignature(
                    clazz = cls,
                    returnType = Boolean::class.javaPrimitiveType,
                    paramTypes = listOf(Intent::class.java),
                    exactReturn = true,
                    exactParams = true,
                    isStatic = false,
                    includeSuperclasses = false
                )
            }

        val binderInitSeCards = map[KEY_BINDER_INIT_SE_CARDS]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }

        val binderDeactivateCurrent = binderClass?.let { cls ->
            ReflectionMatcher.findMethodBySignature(
                clazz = cls,
                returnType = Boolean::class.javaPrimitiveType,
                paramTypes = listOf(Context::class.java, Boolean::class.javaPrimitiveType!!),
                exactReturn = true,
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            )
        }
        val binderDeactivateByAid = binderClass?.let { cls ->
            ReflectionMatcher.findMethodBySignature(
                clazz = cls,
                returnType = Boolean::class.javaPrimitiveType,
                paramTypes = listOf(Context::class.java, String::class.java),
                exactReturn = true,
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            )
        }
        val binderContextRefField = binderClass?.let { cls ->
            ReflectionMatcher.findFieldByType(
                clazz = cls,
                fieldType = WeakReference::class.java,
                exact = false,
                isStatic = false,
                includeSuperclasses = false
            )
        }

        val daemonInitSeCardsWithBundle = map[KEY_DAEMON_INIT_SE_CARDS_BUNDLE]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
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

        val nfcEventHasCardInEse = map[KEY_NFC_MONITOR_HAS_CARD]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }

        if (binderClass == null || binderInitSeCards == null) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "MIUI 14 DaemonSymbols incomplete: binder=$binderClass, initSe=$binderInitSeCards"
            )
        }

        return Miui14DaemonSymbols(
            activateRecordClass = activateRecordClass,
            activateRecordGetInstance = activateRecordGetInstance,
            activateRecordSave = activateRecordSave,
            activateRecordClear = activateRecordClear,
            activateRecordGetAid = activateRecordGetAid,
            activateRecordAidField = activateRecordAidField,
            binderClass = binderClass,
            binderActivateCard = binderActivateCard,
            binderActivateCardIntent = binderActivateCardIntent,
            binderInitSeCards = binderInitSeCards,
            binderDeactivateCurrent = binderDeactivateCurrent,
            binderDeactivateByAid = binderDeactivateByAid,
            binderContextRefField = binderContextRefField,
            daemonInitSeCardsWithBundle = daemonInitSeCardsWithBundle,
            nfcEventHasCardInEse = nfcEventHasCardInEse
        )
    }

    private fun findActivateRecordClass(internalDaemonClass: Class<*>): Class<*>? {
        return internalDaemonClass.declaredClasses.firstOrNull { inner ->
            val hasGetInstance = ReflectionMatcher.findMethodBySignature(
                clazz = inner,
                returnType = inner,
                paramTypes = listOf(Context::class.java),
                exactReturn = true,
                exactParams = true,
                isStatic = true,
                includeSuperclasses = false
            ) != null
            val hasSave = ReflectionMatcher.findMethodBySignature(
                clazz = inner,
                returnType = Void.TYPE,
                paramTypes = listOf(String::class.java, String::class.java, Long::class.javaPrimitiveType!!),
                exactReturn = true,
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            ) != null
            hasGetInstance && hasSave
        }
    }

    private fun findBinderClass(internalDaemonClass: Class<*>): Class<*>? {
        return internalDaemonClass.declaredClasses.firstOrNull { inner ->
            IBinder::class.java.isAssignableFrom(inner)
        }
    }
}
