package com.akinachan.mipayhce.xposed.adapter.miui14.resolve

import android.content.Context
import android.graphics.drawable.Icon
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.dexkit.DexSymbolCache
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Modifier

internal object Miui14QuickSwipeResolver {

    const val KEY_SWITCH_CARD_CLASS = "quick.switchCard.class"
    const val KEY_SWITCH_CARD_REQUIRES_FP = "quick.switchCard.requiresFp"
    const val KEY_SWITCH_CARD_ACTIVATE = "quick.switchCard.activateCard"
    const val KEY_SWITCH_CARD_UPDATE_BALANCE = "quick.switchCard.updateBalance"
    const val KEY_SWITCH_CARD_TOGGLE_FLIP = "quick.switchCard.toggleFlipUi"
    const val KEY_SWITCH_CARD_SHOW_HCI = "quick.switchCard.showHciResult"
    const val KEY_SWITCH_CARD_REPOS_FINGER = "quick.switchCard.reposFingerLayer"
    const val KEY_SWITCH_CARD_REPOS_SWIPE_RES = "quick.switchCard.reposSwipeRes"
    const val KEY_SWITCH_CARD_IS_FLIP_TINY = "quick.switchCard.isFlipTiny"
    const val KEY_SWITCH_CARD_SHOWING_RESULT_FIELD = "quick.switchCard.showingResultField"

    const val KEY_HCI_GET_AID = "quick.hci.getAid"
    const val KEY_HCI_SET_DESC = "quick.hci.setDesc"
    const val KEY_HCI_GET_DESC = "quick.hci.getDesc"
    const val KEY_HCI_IS_SUCCESS = "quick.hci.isSuccess"

    const val KEY_OPT_BLUR_CLASS = "quick.opt.blur.class"
    const val KEY_OPT_SIMPLE_SWIPE_CLASS = "quick.opt.simpleSwipe.class"
    const val KEY_OPT_SIMPLE_SWIPE_TITLE = "quick.opt.simpleSwipe.title"
    const val KEY_OPT_SIMPLE_SWIPE_SUBTITLE = "quick.opt.simpleSwipe.subtitle"
    const val KEY_OPT_ISLAND_CLASS = "quick.opt.island.class"

    private const val CLASS_CARD_INFO = "com.miui.tsmclient.entity.CardInfo"
    private const val CLASS_HCI_EVENT_INFO = "com.miui.tsmclient.hcievent.HciEventInfo"
    private const val CLASS_CARD_STACK_LAYOUT = "com.miui.tsmclient.ui.quick.CardStackLayout"
    private const val CLASS_SLIDE_VIEW = "com.miui.tsmclient.ui.widget.SlideView"
    private const val CLASS_FINGER_LAYER = "com.miui.tsmclient.ui.widget.FingerLayer"

    fun scanWithDexKit(
        bridge: DexKitBridge,
        out: MutableMap<String, String>,
        module: XposedModule
    ) {
        // 1. SwitchCardFragment (may live in an obfuscated top-level package like v6.e0 on MIUI 14)
        var switchCardClassName: String? = null
        try {
            val switchCard = bridge.findClass {
                matcher {
                    usingStrings(
                        "onReceiveHciEvent hciEventInfo ",
                        "com.miui.tsmclient.action.CARD_ACTIVATE"
                    )
                }
            }.firstOrNull() ?: bridge.findClass {
                matcher {
                    usingStrings(
                        "display balance",
                        "com.miui.tsmclient.action.CARD_ACTIVATE"
                    )
                }
            }.firstOrNull()

            if (switchCard != null) {
                switchCardClassName = switchCard.name
                out[KEY_SWITCH_CARD_CLASS] = switchCard.name
                val hierarchyNames = HashSet<String>()
                var cur = switchCard
                while (cur != null) {
                    hierarchyNames.add(cur.name)
                    cur = cur.superClass
                }
                scanSwitchCardMethods(bridge, switchCard.name, hierarchyNames, out, module)
            } else {
                module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 DexKit: SwitchCardFragment not found")
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 DexKit: SwitchCardFragment scan failed", t)
        }

        // 2. HciEventInfo obfuscated getters/setters
        scanHciEventInfoMethods(bridge, switchCardClassName, out, module)

        // 3. Optional BlurManager (absent on older MIUI 14 TSM APKs)
        try {
            val blurClass = bridge.findClass {
                matcher { usingStrings("setMiBackgroundBlurMode") }
            }.firstOrNull()
            if (blurClass != null) {
                out[KEY_OPT_BLUR_CLASS] = blurClass.name
            }
        } catch (_: Throwable) {
        }

        // 4. Optional SimpleSwipe / Island notification helpers (absent on MIUI 14 ref TSM 25.06.13.1.f)
        try {
            val simpleSwipeClass = bridge.findClass {
                matcher { usingStrings("simple_card_swiping_status_success") }
            }.firstOrNull()
            if (simpleSwipeClass != null) {
                out[KEY_OPT_SIMPLE_SWIPE_CLASS] = simpleSwipeClass.name
                val titleMethod = bridge.findMethod {
                    matcher {
                        declaredClass = simpleSwipeClass.name
                        returnType = "java.lang.String"
                        paramTypes("android.content.Context", CLASS_CARD_INFO, CLASS_HCI_EVENT_INFO)
                        usingStrings("simple_card_swiping_status_success")
                    }
                }.firstOrNull()
                if (titleMethod != null) {
                    out[KEY_OPT_SIMPLE_SWIPE_TITLE] = DexSymbolCache.formatMethodDescriptor(
                        titleMethod.className,
                        titleMethod.name,
                        titleMethod.methodSign
                    )
                }
                val subtitleMethod = bridge.findMethod {
                    matcher {
                        declaredClass = simpleSwipeClass.name
                        returnType = "java.lang.String"
                        paramTypes("android.content.Context", CLASS_CARD_INFO, CLASS_HCI_EVENT_INFO)
                    }
                }.firstOrNull { m -> titleMethod == null || m.name != titleMethod.name }
                if (subtitleMethod != null) {
                    out[KEY_OPT_SIMPLE_SWIPE_SUBTITLE] = DexSymbolCache.formatMethodDescriptor(
                        subtitleMethod.className,
                        subtitleMethod.name,
                        subtitleMethod.methodSign
                    )
                }
            }

            val islandClass = bridge.findClass {
                matcher { usingStrings("miui.focus.param", "simple_card_swiping") }
            }.firstOrNull()
            if (islandClass != null) {
                out[KEY_OPT_ISLAND_CLASS] = islandClass.name
            }
        } catch (_: Throwable) {
        }
    }

    private fun scanSwitchCardMethods(
        bridge: DexKitBridge,
        switchCardClassName: String,
        hierarchyNames: Set<String>,
        out: MutableMap<String, String>,
        module: XposedModule
    ) {
        try {
            val reqFp = bridge.findMethod {
                matcher {
                    declaredClass = switchCardClassName
                    returnType = "boolean"
                    paramCount = 0
                    addInvoke {
                        declaredClass = CLASS_CARD_INFO
                        name = "isSecure"
                    }
                }
            }.firstOrNull()
            if (reqFp != null) {
                out[KEY_SWITCH_CARD_REQUIRES_FP] = DexSymbolCache.formatMethodDescriptor(
                    reqFp.className,
                    reqFp.name,
                    reqFp.methodSign
                )
            }

            val activateCard = bridge.findMethod {
                matcher {
                    declaredClass = switchCardClassName
                    returnType = "void"
                    paramTypes(CLASS_CARD_INFO)
                    usingStrings("com.miui.tsmclient.action.CARD_ACTIVATE")
                }
            }.firstOrNull()
            if (activateCard != null) {
                out[KEY_SWITCH_CARD_ACTIVATE] = DexSymbolCache.formatMethodDescriptor(
                    activateCard.className,
                    activateCard.name,
                    activateCard.methodSign
                )
            }

            val updateBalance = bridge.findMethod {
                matcher {
                    declaredClass = switchCardClassName
                    returnType = "void"
                    paramTypes("boolean")
                    usingStrings("display balance", "display postpaid card")
                }
            }.firstOrNull()
            if (updateBalance != null) {
                out[KEY_SWITCH_CARD_UPDATE_BALANCE] = DexSymbolCache.formatMethodDescriptor(
                    updateBalance.className,
                    updateBalance.name,
                    updateBalance.methodSign
                )
            }

            val toggleFlip = bridge.findMethod {
                matcher {
                    declaredClass = switchCardClassName
                    returnType = "void"
                    paramCount = 0
                    usingStrings("toggleUIInFlipDevice")
                }
            }.firstOrNull()
            if (toggleFlip != null) {
                out[KEY_SWITCH_CARD_TOGGLE_FLIP] = DexSymbolCache.formatMethodDescriptor(
                    toggleFlip.className,
                    toggleFlip.name,
                    toggleFlip.methodSign
                )
            }

            val showHci = bridge.findMethod {
                matcher {
                    declaredClass = switchCardClassName
                    returnType = "void"
                    paramTypes(CLASS_HCI_EVENT_INFO)
                    usingStrings("onReceiveHciEvent hciEventInfo ")
                }
            }.firstOrNull()
            if (showHci != null) {
                out[KEY_SWITCH_CARD_SHOW_HCI] = DexSymbolCache.formatMethodDescriptor(
                    showHci.className,
                    showHci.name,
                    showHci.methodSign
                )
            }

            // showingResultField: boolean field written in showHciResult AND read in toggleFlipUi
            if (showHci != null && toggleFlip != null) {
                val showBoolFields = showHci.usingFields
                    .filter { it.usingType.isWrite() }
                    .map { it.field }
                    .filter { it.declaredClassName == switchCardClassName && it.typeName == "boolean" }
                    .map { it.name }
                    .toSet()
                val toggleBoolField = toggleFlip.usingFields
                    .filter { it.usingType.isRead() }
                    .map { it.field }
                    .firstOrNull {
                        it.declaredClassName == switchCardClassName &&
                            it.typeName == "boolean" &&
                            it.name in showBoolFields
                    }
                if (toggleBoolField != null) {
                    out[KEY_SWITCH_CARD_SHOWING_RESULT_FIELD] = DexSymbolCache.formatFieldDescriptor(
                        toggleBoolField.declaredClassName,
                        toggleBoolField.name,
                        toggleBoolField.typeSign
                    )
                }
            }

            // repositionFingerLayer: () -> void that uses FingerLayer field, invokes FingerLayer.post
            // (or setVisibility), and does NOT call getResources() (excludes full layout-rebuild methods).
            val reposFinger = bridge.findMethod {
                matcher {
                    declaredClass = switchCardClassName
                    returnType = "void"
                    paramCount = 0
                    addInvoke {
                        name = "post"
                        paramTypes("java.lang.Runnable")
                    }
                }
            }.firstOrNull { m ->
                m.usingFields.any { it.field.typeName == CLASS_FINGER_LAYER } &&
                    m.invokes.none { it.name == "getResources" } &&
                    (
                        m.invokes.any { it.className == CLASS_FINGER_LAYER && it.name == "post" } ||
                            m.invokes.any { it.name == "setVisibility" }
                        )
            }
            if (reposFinger != null) {
                out[KEY_SWITCH_CARD_REPOS_FINGER] = DexSymbolCache.formatMethodDescriptor(
                    reposFinger.className,
                    reposFinger.name,
                    reposFinger.methodSign
                )
            }

            // repositionSwipeResources: private (View) -> void invoking View.post and getResources
            val reposSwipe = bridge.findMethod {
                matcher {
                    declaredClass = switchCardClassName
                    returnType = "void"
                    paramTypes("android.view.View")
                    addInvoke {
                        name = "post"
                        paramTypes("java.lang.Runnable")
                    }
                    addInvoke { name = "getResources" }
                }
            }.firstOrNull()
            if (reposSwipe != null) {
                out[KEY_SWITCH_CARD_REPOS_SWIPE_RES] = DexSymbolCache.formatMethodDescriptor(
                    reposSwipe.className,
                    reposSwipe.name,
                    reposSwipe.methodSign
                )
            }

            // isFlipTinyScreen: () -> boolean strictly on SwitchCardFragment's superclass hierarchy
            val isFlipTiny = bridge.findMethod {
                matcher {
                    returnType = "boolean"
                    paramCount = 0
                    addInvoke { name = "isFlipDeviceTinyScreen" }
                }
            }.firstOrNull { it.className in hierarchyNames }
            if (isFlipTiny != null) {
                out[KEY_SWITCH_CARD_IS_FLIP_TINY] = DexSymbolCache.formatMethodDescriptor(
                    isFlipTiny.className,
                    isFlipTiny.name,
                    isFlipTiny.methodSign
                )
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 DexKit: SwitchCardFragment method scan failed", t)
        }
    }

    private fun scanHciEventInfoMethods(
        bridge: DexKitBridge,
        switchCardClassName: String?,
        out: MutableMap<String, String>,
        module: XposedModule
    ) {
        try {
            // getAid(): () -> String invoking TextUtils.isEmpty
            val getAid = bridge.findMethod {
                matcher {
                    declaredClass = CLASS_HCI_EVENT_INFO
                    returnType = "java.lang.String"
                    paramCount = 0
                    addInvoke {
                        declaredClass = "android.text.TextUtils"
                        name = "isEmpty"
                    }
                }
            }.firstOrNull()
            if (getAid != null) {
                out[KEY_HCI_GET_AID] = DexSymbolCache.formatMethodDescriptor(
                    getAid.className,
                    getAid.name,
                    getAid.methodSign
                )
            }

            // isSuccess(): () -> boolean reading the unique boolean field on HciEventInfo
            val isSuccess = bridge.findMethod {
                matcher {
                    declaredClass = CLASS_HCI_EVENT_INFO
                    returnType = "boolean"
                    paramCount = 0
                }
            }.firstOrNull { m ->
                m.usingFields.any {
                    it.field.declaredClassName == CLASS_HCI_EVENT_INFO && it.field.typeName == "boolean"
                }
            }
            if (isSuccess != null) {
                out[KEY_HCI_IS_SUCCESS] = DexSymbolCache.formatMethodDescriptor(
                    isSuccess.className,
                    isSuccess.name,
                    isSuccess.methodSign
                )
            }

            // setDescription(String): (String) -> void on HciEventInfo called alongside setSuccess(boolean)
            val setSuccess = bridge.findMethod {
                matcher {
                    declaredClass = CLASS_HCI_EVENT_INFO
                    returnType = "void"
                    paramTypes("boolean")
                }
            }.firstOrNull()

            val setDescMethod = if (switchCardClassName != null && setSuccess != null) {
                val callers = bridge.findMethod {
                    matcher {
                        declaredClass = switchCardClassName
                        addInvoke {
                            declaredClass = CLASS_HCI_EVENT_INFO
                            name = setSuccess.name
                            paramTypes("boolean")
                        }
                    }
                }
                callers.firstNotNullOfOrNull { caller ->
                    caller.invokes.firstOrNull { inv ->
                        inv.className == CLASS_HCI_EVENT_INFO &&
                            inv.returnTypeName == "void" &&
                            inv.paramTypeNames == listOf("java.lang.String")
                    }
                }
            } else {
                null
            }

            if (setDescMethod != null) {
                out[KEY_HCI_SET_DESC] = DexSymbolCache.formatMethodDescriptor(
                    setDescMethod.className,
                    setDescMethod.name,
                    setDescMethod.methodSign
                )
                val descField = setDescMethod.usingFields
                    .filter { it.usingType.isWrite() }
                    .map { it.field }
                    .firstOrNull { it.declaredClassName == CLASS_HCI_EVENT_INFO && it.typeName == "java.lang.String" }
                if (descField != null) {
                    val getDesc = bridge.findMethod {
                        matcher {
                            declaredClass = CLASS_HCI_EVENT_INFO
                            returnType = "java.lang.String"
                            paramCount = 0
                        }
                    }.firstOrNull { m ->
                        m.name != "toString" &&
                            m.usingFields.any {
                                it.field.declaredClassName == descField.declaredClassName &&
                                    it.field.name == descField.name
                            }
                    }
                    if (getDesc != null) {
                        out[KEY_HCI_GET_DESC] = DexSymbolCache.formatMethodDescriptor(
                            getDesc.className,
                            getDesc.name,
                            getDesc.methodSign
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 DexKit: HciEventInfo scan failed", t)
        }
    }

    fun hydrateHci(
        classLoader: ClassLoader,
        map: Map<String, String>,
        module: XposedModule
    ): Miui14HciSymbols {
        val hciClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_HCI_EVENT_INFO)
        val typeEnumClass = hciClass?.declaredClasses?.firstOrNull { inner ->
            inner.isEnum && inner.enumConstants?.any { (it as? Enum<*>)?.name == "NonTransaction" } == true
        }
        val fiveArgCtor = hciClass?.let { cls ->
            ReflectionMatcher.findConstructor(
                cls,
                String::class.java,
                Long::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!
            )
        }
        val twoArgCtor = if (hciClass != null && typeEnumClass != null) {
            ReflectionMatcher.findConstructor(hciClass, String::class.java, typeEnumClass)
        } else {
            null
        }
        val typeEnumField = if (hciClass != null && typeEnumClass != null) {
            ReflectionMatcher.findFieldByType(
                clazz = hciClass,
                fieldType = typeEnumClass,
                exact = true,
                isStatic = false,
                includeSuperclasses = false
            )
        } else {
            null
        }
        val successField = hciClass?.let { cls ->
            ReflectionMatcher.findFieldByType(
                clazz = cls,
                fieldType = Boolean::class.javaPrimitiveType!!,
                exact = true,
                isStatic = false,
                includeSuperclasses = false
            )
        }
        val setSuccess = hciClass?.let { cls ->
            ReflectionMatcher.findMethodBySignature(
                clazz = cls,
                returnType = Void.TYPE,
                paramTypes = listOf(Boolean::class.javaPrimitiveType!!),
                exactReturn = true,
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            )
        }
        val isSuccess = map[KEY_HCI_IS_SUCCESS]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
        val getExtra = hciClass?.let { cls ->
            ReflectionMatcher.findMethodBySignature(
                clazz = cls,
                returnType = Bundle::class.java,
                paramTypes = emptyList(),
                exactReturn = true,
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            )
        }
        val setExtra = hciClass?.let { cls ->
            ReflectionMatcher.findMethodBySignature(
                clazz = cls,
                returnType = Void.TYPE,
                paramTypes = listOf(Bundle::class.java),
                exactReturn = true,
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            )
        }
        val getAid = map[KEY_HCI_GET_AID]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
        val setDescription = map[KEY_HCI_SET_DESC]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
        val getDescription = map[KEY_HCI_GET_DESC]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }

        if (hciClass == null || typeEnumClass == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 HciSymbols incomplete: hci=$hciClass")
        }

        return Miui14HciSymbols(
            hciEventInfoClass = hciClass,
            hciTypeEnumClass = typeEnumClass,
            hciFiveArgCtor = fiveArgCtor,
            hciTwoArgCtor = twoArgCtor,
            hciTypeEnumField = typeEnumField,
            hciSuccessField = successField,
            hciSetSuccess = setSuccess,
            hciIsSuccess = isSuccess,
            hciGetExtra = getExtra,
            hciSetExtra = setExtra,
            hciGetAid = getAid,
            hciSetDescription = setDescription,
            hciGetDescription = getDescription
        )
    }

    fun hydrateSwitchCard(
        classLoader: ClassLoader,
        map: Map<String, String>,
        module: XposedModule
    ): Miui14SwitchCardSymbols {
        val fragmentClass = map[KEY_SWITCH_CARD_CLASS]?.let { DexSymbolCache.resolveClass(classLoader, it) }
        val cardInfoClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_CARD_INFO)
        val cardStackClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_CARD_STACK_LAYOUT)
        val slideViewClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_SLIDE_VIEW)

        val onViewCreated = fragmentClass?.let { cls ->
            ReflectionMatcher.findMethodBySignature(
                clazz = cls,
                returnType = Void.TYPE,
                paramTypes = listOf(View::class.java, Bundle::class.java),
                exactReturn = true,
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            ) ?: ReflectionMatcher.findMethodByName(cls, "onViewCreated", View::class.java, Bundle::class.java)
        }
        val onDestroyView = fragmentClass?.let { cls ->
            ReflectionMatcher.findMethodByName(cls, "onDestroyView")
        }

        val requiresFingerprint = map[KEY_SWITCH_CARD_REQUIRES_FP]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
        val activateCard = map[KEY_SWITCH_CARD_ACTIVATE]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
        val updateBalance = map[KEY_SWITCH_CARD_UPDATE_BALANCE]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
        val toggleFlipUi = map[KEY_SWITCH_CARD_TOGGLE_FLIP]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
        val showHciResult = map[KEY_SWITCH_CARD_SHOW_HCI]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
        val repositionFingerLayer = map[KEY_SWITCH_CARD_REPOS_FINGER]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
        val repositionSwipeResources = map[KEY_SWITCH_CARD_REPOS_SWIPE_RES]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
        val isFlipTinyScreen = map[KEY_SWITCH_CARD_IS_FLIP_TINY]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = true) }

        val cardStackField = if (fragmentClass != null && cardStackClass != null) {
            ReflectionMatcher.findFieldByType(
                clazz = fragmentClass,
                fieldType = cardStackClass,
                exact = false,
                isStatic = false,
                includeSuperclasses = false
            )
        } else {
            null
        }
        val topSlideViewField = if (fragmentClass != null && slideViewClass != null) {
            ReflectionMatcher.findFieldByType(
                clazz = fragmentClass,
                fieldType = slideViewClass,
                exact = false,
                isStatic = false,
                includeSuperclasses = false
            )
        } else {
            null
        }

        // StackItemList extends ArrayList<StackItem>
        val stackListField = fragmentClass?.let { cls ->
            ReflectionMatcher.findField(cls, includeSuperclasses = false) { f ->
                !Modifier.isStatic(f.modifiers) &&
                    ArrayList::class.java.isAssignableFrom(f.type) &&
                    f.type != ArrayList::class.java
            }
        }
        val stackItemClass = stackListField?.let { listField ->
            ReflectionMatcher.getParameterizedTypeArgument(listField.type.genericSuperclass, 0)
        } ?: if (fragmentClass != null && cardInfoClass != null) {
            // Structural fallback: field in com.miui.tsmclient.ui.quick whose class holds a single CardInfo field
            ReflectionMatcher.findField(fragmentClass, includeSuperclasses = false) { f ->
                !Modifier.isStatic(f.modifiers) &&
                    f.type.name.startsWith("com.miui.tsmclient.ui.quick.") &&
                    !List::class.java.isAssignableFrom(f.type) &&
                    ReflectionMatcher.findFieldByType(f.type, cardInfoClass, exact = true, isStatic = false, includeSuperclasses = false) != null
            }?.type
        } else {
            null
        }

        val activeStackItemField = if (fragmentClass != null && stackItemClass != null) {
            ReflectionMatcher.findFieldByType(
                clazz = fragmentClass,
                fieldType = stackItemClass,
                exact = true,
                isStatic = false,
                includeSuperclasses = false
            )
        } else {
            null
        }

        val stackItemGetCardInfo = if (stackItemClass != null && cardInfoClass != null) {
            ReflectionMatcher.findMethodBySignature(
                clazz = stackItemClass,
                returnType = cardInfoClass,
                paramTypes = emptyList(),
                exactReturn = true,
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            )
        } else {
            null
        }
        val stackItemCardInfoField = if (stackItemClass != null && cardInfoClass != null) {
            ReflectionMatcher.findFieldByType(
                clazz = stackItemClass,
                fieldType = cardInfoClass,
                exact = true,
                isStatic = false,
                includeSuperclasses = false
            )
        } else {
            null
        }

        val showingResultField = map[KEY_SWITCH_CARD_SHOWING_RESULT_FIELD]
            ?.let { DexSymbolCache.resolveField(classLoader, it, includeSuperclasses = false) }

        val cardStackIsPoppedUp = cardStackClass?.let { cls ->
            ReflectionMatcher.findMethod(cls, includeSuperclasses = false) { m ->
                Modifier.isPublic(m.modifiers) &&
                    !Modifier.isStatic(m.modifiers) &&
                    m.parameterTypes.isEmpty() &&
                    m.returnType == Boolean::class.javaPrimitiveType
            }
        }

        if (fragmentClass == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 SwitchCardSymbols: SwitchCardFragment not resolved")
        }

        return Miui14SwitchCardSymbols(
            fragmentClass = fragmentClass,
            onViewCreated = onViewCreated,
            onDestroyView = onDestroyView,
            requiresFingerprint = requiresFingerprint,
            activateCard = activateCard,
            updateBalance = updateBalance,
            toggleFlipUi = toggleFlipUi,
            showHciResult = showHciResult,
            repositionFingerLayer = repositionFingerLayer,
            repositionSwipeResources = repositionSwipeResources,
            isFlipTinyScreen = isFlipTinyScreen,
            cardStackField = cardStackField,
            topSlideViewField = topSlideViewField,
            activeStackItemField = activeStackItemField,
            stackListField = stackListField,
            showingResultField = showingResultField,
            stackItemGetCardInfo = stackItemGetCardInfo,
            stackItemCardInfoField = stackItemCardInfoField,
            cardStackIsPoppedUp = cardStackIsPoppedUp
        )
    }

    fun hydrateOptionalBlur(
        classLoader: ClassLoader,
        map: Map<String, String>
    ): Miui14OptionalBlurSymbols? {
        val blurClass = map[KEY_OPT_BLUR_CLASS]?.let { DexSymbolCache.resolveClass(classLoader, it) }
            ?: return null
        val getInstance = ReflectionMatcher.findMethodBySignature(
            clazz = blurClass,
            returnType = blurClass,
            paramTypes = emptyList(),
            exactReturn = true,
            exactParams = true,
            isStatic = true,
            includeSuperclasses = false
        ) ?: return null
        val applyBlur = ReflectionMatcher.findMethodBySignature(
            clazz = blurClass,
            returnType = Void.TYPE,
            paramTypes = listOf(Context::class.java, View::class.java),
            exactReturn = true,
            exactParams = true,
            isStatic = false,
            includeSuperclasses = false
        ) ?: return null
        return Miui14OptionalBlurSymbols(blurClass, getInstance, applyBlur)
    }

    fun hydrateOptionalSimpleSwipe(
        classLoader: ClassLoader,
        map: Map<String, String>
    ): Miui14OptionalSimpleSwipeSymbols? {
        val utilClass = map[KEY_OPT_SIMPLE_SWIPE_CLASS]?.let { DexSymbolCache.resolveClass(classLoader, it) }
            ?: return null
        val cardInfoClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_CARD_INFO)
        val hciClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_HCI_EVENT_INFO)

        val callbackClass = utilClass.declaredClasses.firstOrNull { inner ->
            ReflectionMatcher.findMethodBySignature(
                clazz = inner,
                returnType = Void.TYPE,
                paramTypes = listOf(Icon::class.java),
                exactReturn = true,
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            ) != null
        }
        val callbackOnSuccess = callbackClass?.let { cls ->
            ReflectionMatcher.findMethodBySignature(
                clazz = cls,
                returnType = Void.TYPE,
                paramTypes = listOf(Icon::class.java),
                exactReturn = true,
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            )
        }
        val loadIcon = callbackClass?.let { cb ->
            ReflectionMatcher.findMethodBySignature(
                clazz = utilClass,
                returnType = Void.TYPE,
                paramTypes = listOf(Context::class.java, String::class.java, cb),
                exactReturn = true,
                exactParams = true,
                isStatic = true,
                includeSuperclasses = false
            )
        }
        val preloadCard = cardInfoClass?.let { ci ->
            ReflectionMatcher.findMethodBySignature(
                clazz = utilClass,
                returnType = Void.TYPE,
                paramTypes = listOf(Context::class.java, ci),
                exactReturn = true,
                exactParams = true,
                isStatic = true,
                includeSuperclasses = false
            )
        }
        val buildTitle = map[KEY_OPT_SIMPLE_SWIPE_TITLE]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
        val buildSubtitle = map[KEY_OPT_SIMPLE_SWIPE_SUBTITLE]
            ?.let { DexSymbolCache.resolveMethod(classLoader, it, includeSuperclasses = false) }
        val buildRemoteViews = if (cardInfoClass != null && hciClass != null) {
            ReflectionMatcher.findMethodBySignature(
                clazz = utilClass,
                returnType = RemoteViews::class.java,
                paramTypes = listOf(Context::class.java, cardInfoClass, hciClass, Icon::class.java),
                exactReturn = true,
                exactParams = true,
                isStatic = true,
                includeSuperclasses = false
            )
        } else {
            null
        }
        val showNotification = if (cardInfoClass != null && hciClass != null) {
            ReflectionMatcher.findMethodBySignature(
                clazz = utilClass,
                returnType = Void.TYPE,
                paramTypes = listOf(Context::class.java, cardInfoClass, hciClass),
                exactReturn = true,
                exactParams = true,
                isStatic = true,
                includeSuperclasses = false
            )
        } else {
            null
        }
        val islandIsAvailable = map[KEY_OPT_ISLAND_CLASS]
            ?.let { DexSymbolCache.resolveClass(classLoader, it) }
            ?.let { islandCls ->
                ReflectionMatcher.findMethodBySignature(
                    clazz = islandCls,
                    returnType = Boolean::class.javaPrimitiveType,
                    paramTypes = listOf(Context::class.java),
                    exactReturn = true,
                    exactParams = true,
                    isStatic = true,
                    includeSuperclasses = false
                )
            }

        return Miui14OptionalSimpleSwipeSymbols(
            utilClass = utilClass,
            iconCallbackClass = callbackClass,
            iconCallbackOnSuccess = callbackOnSuccess,
            loadIconMethod = loadIcon,
            preloadCardMethod = preloadCard,
            buildTitleMethod = buildTitle,
            buildSubtitleMethod = buildSubtitle,
            buildRemoteViewsMethod = buildRemoteViews,
            showNotificationMethod = showNotification,
            islandIsAvailableMethod = islandIsAvailable
        )
    }
}
