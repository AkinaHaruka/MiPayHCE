package com.akinachan.mipayhce.xposed.adapter.hyperos.resolve

import android.content.Context
import android.location.Location
import android.os.Bundle
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.CLASS_HCI_EVENT_INFO
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.CLASS_NFC_EVENT_MONITOR_SERVICE
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.CLASS_UPLOAD_HCI_WORKER
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_HCI_AID_FIELD
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_HCI_DESCRIPTION_FIELD
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_HCI_GET_AID
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_HCI_GET_DESCRIPTION
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_HCI_IS_SUCCESS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_HCI_SET_DESCRIPTION
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_ISLAND_AVAILABLE
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SIMPLE_SWIPE_CALLBACK_ON_SUCCESS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SIMPLE_SWIPE_CLASS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SIMPLE_SWIPE_LOAD_ICON
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SIMPLE_SWIPE_PRELOAD
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SIMPLE_SWIPE_REMOTE_VIEWS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SIMPLE_SWIPE_SHOW
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SIMPLE_SWIPE_SUBTITLE
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SIMPLE_SWIPE_TITLE
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_CARD_INFO
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_CONTEXT
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_ICON
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_REMOTE_VIEWS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_STRING
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.formatField
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.formatMethod
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.resolveClass
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.resolveField
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.resolveMethod
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.ClassData
import org.luckypray.dexkit.result.MethodData
import java.lang.reflect.Modifier

internal object HyperOsHciNotificationResolver {

    fun scanNotification(
        bridge: DexKitBridge,
        out: MutableMap<String, String>
    ): MethodData? {
        val utilClass = runCatching {
            bridge.findClass {
                searchPackages = listOf("com.miui.tsmclient.util")
                matcher {
                    usingStrings(
                        "createSimpleCardSwipingNotification",
                        "miui.focus.rv",
                        "miui.focus.param.custom"
                    )
                }
            }.firstOrNull()
        }.getOrNull()

        var subtitleMethod: MethodData? = null
        if (utilClass != null) {
            out[K_SIMPLE_SWIPE_CLASS] = utilClass.name

            utilClass.methods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT, T_CARD_INFO, CLASS_HCI_EVENT_INFO) &&
                    m.returnTypeName == "void"
            }?.let { out[K_SIMPLE_SWIPE_SHOW] = formatMethod(it) }

            utilClass.methods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT, T_CARD_INFO) &&
                    m.returnTypeName == "void"
            }?.let { out[K_SIMPLE_SWIPE_PRELOAD] = formatMethod(it) }

            utilClass.methods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT, T_CARD_INFO, CLASS_HCI_EVENT_INFO, T_ICON) &&
                    m.returnTypeName == T_REMOTE_VIEWS
            }?.let { out[K_SIMPLE_SWIPE_REMOTE_VIEWS] = formatMethod(it) }

            val stringMethods = utilClass.methods.filter { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT, T_CARD_INFO, CLASS_HCI_EVENT_INFO) &&
                    m.returnTypeName == T_STRING
            }

            val titleMethod = stringMethods.firstOrNull { m ->
                m.invokes.any { inv -> inv.className == T_CARD_INFO && inv.methodName == "getCardName" }
            }
            titleMethod?.let { out[K_SIMPLE_SWIPE_TITLE] = formatMethod(it) }

            subtitleMethod = stringMethods.firstOrNull { m ->
                m.methodName != titleMethod?.methodName &&
                    !m.usingStrings.contains("islandFirstFloat") &&
                    m.invokes.any { inv -> inv.className == T_CARD_INFO && inv.methodName == "isTransCard" }
            }
            subtitleMethod?.let { out[K_SIMPLE_SWIPE_SUBTITLE] = formatMethod(it) }

            val loadIconMethod = utilClass.methods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.paramCount == 3 &&
                    m.paramTypeNames[0] == T_CONTEXT &&
                    m.paramTypeNames[1] == T_STRING &&
                    m.paramTypeNames[2].startsWith("${utilClass.name}$") &&
                    m.returnTypeName == "void"
            }
            if (loadIconMethod != null) {
                out[K_SIMPLE_SWIPE_LOAD_ICON] = formatMethod(loadIconMethod)
                val callbackClass = bridge.getClassData(loadIconMethod.paramTypeNames[2])
                callbackClass?.methods?.firstOrNull { m ->
                    m.paramTypeNames == listOf(T_ICON) && m.returnTypeName == "void"
                }?.let { out[K_SIMPLE_SWIPE_CALLBACK_ON_SUCCESS] = formatMethod(it) }
            }
        }

        // Optional: IslandManager.isSimpleCardSwipeAvailable(Context) -> boolean
        runCatching {
            bridge.findMethod {
                matcher {
                    modifiers = Modifier.STATIC
                    paramTypes(T_CONTEXT)
                    returnType = "boolean"
                    usingStrings(
                        "isSimpleCardSwipeAvailable isAppForeground:",
                        "miui.systemui.plugin.nfc_dynamic"
                    )
                }
            }.firstOrNull()
        }.getOrNull()?.let { out[K_ISLAND_AVAILABLE] = formatMethod(it) }

        return subtitleMethod
    }

    fun scanHci(
        bridge: DexKitBridge,
        switchFragment: ClassData?,
        simpleSwipeSubtitle: MethodData?,
        out: MutableMap<String, String>
    ) {
        val hciClass = bridge.getClassData(CLASS_HCI_EVENT_INFO) ?: return

        // getAid(): () -> String invoking TextUtils.isEmpty
        hciClass.methods.firstOrNull { m ->
            !Modifier.isStatic(m.modifiers) &&
                m.paramCount == 0 &&
                m.returnTypeName == T_STRING &&
                m.invokes.any { inv ->
                    inv.className == "android.text.TextUtils" && inv.methodName == "isEmpty"
                }
        }?.let { out[K_HCI_GET_AID] = formatMethod(it) }

        // isSuccess(): () -> boolean reading the unique boolean field of HciEventInfo
        val isSuccessField = hciClass.fields.firstOrNull { f ->
            !Modifier.isStatic(f.modifiers) && f.typeName == "boolean"
        }
        if (isSuccessField != null) {
            hciClass.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramCount == 0 &&
                    m.returnTypeName == "boolean" &&
                    m.usingFields.any { uf ->
                        uf.field.className == hciClass.name && uf.field.fieldName == isSuccessField.fieldName
                    }
            }?.let { out[K_HCI_IS_SUCCESS] = formatMethod(it) }
        }

        // getDescription(): () -> String reading a String field, invoked by simpleSwipeSubtitle (or showHciResult)
        val hciStringGetters = hciClass.methods.filter { m ->
            !Modifier.isStatic(m.modifiers) &&
                m.paramCount == 0 &&
                m.returnTypeName == T_STRING &&
                m.usingFields.any { uf ->
                    uf.field.className == hciClass.name && uf.field.typeName == T_STRING
                }
        }

        var getDescMethod: MethodData? = simpleSwipeSubtitle?.invokes?.firstNotNullOfOrNull { inv ->
            if (inv.className == hciClass.name) {
                hciStringGetters.firstOrNull { it.methodName == inv.methodName && it.methodSign == inv.methodSign }
            } else {
                null
            }
        }
        if (getDescMethod == null && switchFragment != null) {
            val showHci = switchFragment.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(CLASS_HCI_EVENT_INFO) &&
                    m.returnTypeName == "void"
            }
            val getAidDesc = out[K_HCI_GET_AID]
            getDescMethod = showHci?.invokes?.firstNotNullOfOrNull { inv ->
                if (inv.className == hciClass.name) {
                    hciStringGetters.firstOrNull { candidate ->
                        candidate.methodName == inv.methodName &&
                            candidate.methodSign == inv.methodSign &&
                            formatMethod(candidate) != getAidDesc &&
                            candidate.usingFields.size == 1 &&
                            candidate.callers.none { c -> c.className == CLASS_NFC_EVENT_MONITOR_SERVICE }
                    }
                } else {
                    null
                }
            }
        }

        if (getDescMethod != null) {
            out[K_HCI_GET_DESCRIPTION] = formatMethod(getDescMethod)
            val descField = getDescMethod.usingFields.firstOrNull { uf ->
                uf.field.className == hciClass.name && uf.field.typeName == T_STRING
            }?.field
            if (descField != null) {
                out[K_HCI_DESCRIPTION_FIELD] = formatField(descField)
                hciClass.methods.firstOrNull { m ->
                    !Modifier.isStatic(m.modifiers) &&
                        m.paramTypeNames == listOf(T_STRING) &&
                        m.returnTypeName == "void" &&
                        m.usingFields.any { uf ->
                            uf.field.className == hciClass.name && uf.field.fieldName == descField.fieldName
                        }
                }?.let { out[K_HCI_SET_DESCRIPTION] = formatMethod(it) }
            }
        }

        // Aid field on HciEventInfo (written by 2-arg constructor HciEventInfo(String, Enum))
        val twoArgCtor = hciClass.methods.firstOrNull { m ->
            m.isConstructor && m.paramCount == 2 && m.paramTypeNames[0] == T_STRING
        }
        twoArgCtor?.usingFields?.firstOrNull { uf ->
            uf.field.className == hciClass.name && uf.field.typeName == T_STRING
        }?.field?.let { out[K_HCI_AID_FIELD] = formatField(it) }
    }

    fun hydrateNotification(
        classLoader: ClassLoader,
        map: Map<String, String>
    ): HyperOsWalletSchema.NotificationSymbols {
        return HyperOsWalletSchema.NotificationSymbols(
            simpleSwipeUtilClass = resolveClass(classLoader, map[K_SIMPLE_SWIPE_CLASS]),
            simpleSwipeLoadIcon = resolveMethod(classLoader, map[K_SIMPLE_SWIPE_LOAD_ICON]),
            simpleSwipeCallbackOnSuccess = resolveMethod(classLoader, map[K_SIMPLE_SWIPE_CALLBACK_ON_SUCCESS]),
            simpleSwipePreload = resolveMethod(classLoader, map[K_SIMPLE_SWIPE_PRELOAD]),
            simpleSwipeShow = resolveMethod(classLoader, map[K_SIMPLE_SWIPE_SHOW]),
            simpleSwipeTitle = resolveMethod(classLoader, map[K_SIMPLE_SWIPE_TITLE]),
            simpleSwipeSubtitle = resolveMethod(classLoader, map[K_SIMPLE_SWIPE_SUBTITLE]),
            simpleSwipeRemoteViews = resolveMethod(classLoader, map[K_SIMPLE_SWIPE_REMOTE_VIEWS]),
            islandManagerIsAvailable = resolveMethod(classLoader, map[K_ISLAND_AVAILABLE])
        )
    }

    fun hydrateHci(
        classLoader: ClassLoader,
        map: Map<String, String>
    ): HyperOsWalletSchema.HciSymbols {
        val hciClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_HCI_EVENT_INFO)
        val cardInfoClass = ReflectionMatcher.loadClassOrNull(classLoader, T_CARD_INFO)
        val workerClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_UPLOAD_HCI_WORKER)

        val uploadMethod = if (workerClass != null && hciClass != null && cardInfoClass != null) {
            ReflectionMatcher.findMethodBySignature(
                clazz = workerClass,
                returnType = Void.TYPE,
                paramTypes = listOf(Context::class.java, hciClass, cardInfoClass, Location::class.java),
                exactReturn = true,
                exactParams = true,
                isStatic = true,
                includeSuperclasses = false
            )
        } else {
            null
        }

        if (hciClass == null) {
            return HyperOsWalletSchema.HciSymbols(uploadHciEventMethod = uploadMethod)
        }

        val typeEnumClass = hciClass.declaredClasses.firstOrNull { inner ->
            inner.isEnum && inner.enumConstants?.any { (it as? Enum<*>)?.name == "NonTransaction" } == true
        }
        val nonTxEnum = typeEnumClass?.enumConstants?.firstOrNull {
            (it as? Enum<*>)?.name == "NonTransaction"
        }

        val fiveArgCtor = ReflectionMatcher.findConstructor(
            hciClass,
            String::class.java,
            Long::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!
        )
        val twoArgCtor = typeEnumClass?.let { enumCls ->
            ReflectionMatcher.findConstructor(hciClass, String::class.java, enumCls)
        }
        val typeField = typeEnumClass?.let { enumCls ->
            ReflectionMatcher.findFieldByType(hciClass, enumCls, exact = true, isStatic = false, includeSuperclasses = false)
        }
        val isSuccessField = ReflectionMatcher.findFieldByType(
            hciClass,
            Boolean::class.javaPrimitiveType!!,
            exact = true,
            isStatic = false,
            includeSuperclasses = false
        )
        val setSuccess = ReflectionMatcher.findMethodBySignature(
            clazz = hciClass,
            returnType = Void.TYPE,
            paramTypes = listOf(Boolean::class.javaPrimitiveType!!),
            exactReturn = true,
            exactParams = true,
            isStatic = false,
            includeSuperclasses = false
        )
        val setExtra = ReflectionMatcher.findMethodBySignature(
            clazz = hciClass,
            returnType = Void.TYPE,
            paramTypes = listOf(Bundle::class.java),
            exactReturn = true,
            exactParams = true,
            isStatic = false,
            includeSuperclasses = false
        )
        val getExtra = ReflectionMatcher.findMethodBySignature(
            clazz = hciClass,
            returnType = Bundle::class.java,
            paramTypes = emptyList(),
            exactReturn = true,
            exactParams = true,
            isStatic = false,
            includeSuperclasses = false
        )

        return HyperOsWalletSchema.HciSymbols(
            hciEventInfoClass = hciClass,
            hciTypeEnumClass = typeEnumClass,
            hciNonTransactionEnum = nonTxEnum,
            hciFiveArgCtor = fiveArgCtor,
            hciTwoArgCtor = twoArgCtor,
            hciTypeField = typeField,
            hciIsSuccessField = isSuccessField,
            hciSetSuccess = setSuccess,
            hciIsSuccess = resolveMethod(classLoader, map[K_HCI_IS_SUCCESS]),
            hciSetExtra = setExtra,
            hciGetExtra = getExtra,
            hciGetAid = resolveMethod(classLoader, map[K_HCI_GET_AID]),
            hciAidField = resolveField(classLoader, map[K_HCI_AID_FIELD]),
            hciDescriptionField = resolveField(classLoader, map[K_HCI_DESCRIPTION_FIELD]),
            hciGetDescription = resolveMethod(classLoader, map[K_HCI_GET_DESCRIPTION]),
            hciSetDescription = resolveMethod(classLoader, map[K_HCI_SET_DESCRIPTION]),
            uploadHciEventMethod = uploadMethod
        )
    }
}
