package com.akinachan.mipayhce.xposed.adapter.hyperos.resolve

import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.CLASS_CARD_STACK_ADAPTER
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.CLASS_CARD_STACK_LAYOUT
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.CLASS_FINGER_LAYER
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.CLASS_HCI_EVENT_INFO
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.CLASS_SLIDE_VIEW
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_BLUR_MANAGER_APPLY
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_BLUR_MANAGER_CLASS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_BLUR_MANAGER_GET_INSTANCE
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_CARD_STACK_IS_POPPED_UP
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_FRAGMENT_APPLY_BLUR
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_FRAGMENT_GET_BLUR_MANAGER
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_RECHARGE_LISTENER_CLASS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_RECHARGE_ON_VALID_CLICK
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SWITCH_ACTIVATE_CARD
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SWITCH_FADE_IN_VIEW
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SWITCH_FRAGMENT_CLASS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SWITCH_IS_FLIP_TINY
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SWITCH_ON_VIEW_CREATED
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SWITCH_PAYING_FLAG_FIELD
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SWITCH_REPOSITION_FINGER_LAYER
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SWITCH_REPOSITION_SWIPE_RES
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SWITCH_REQUIRES_FP
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SWITCH_SHOWING_RESULT_FIELD
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SWITCH_SHOW_HCI_RESULT
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SWITCH_TOGGLE_FLIP_UI
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SWITCH_UPDATE_BALANCE
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_BUNDLE
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_CARD_INFO
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_CONTEXT
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.T_VIEW
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.formatField
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.formatMethod
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.resolveClass
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.resolveField
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.resolveMethod
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.ClassData
import org.luckypray.dexkit.result.MethodData
import java.lang.reflect.Modifier

internal object HyperOsQuickSwipeResolver {

    fun scan(
        bridge: DexKitBridge,
        out: MutableMap<String, String>,
        module: XposedModule
    ): ClassData? {
        val switchFragment = runCatching {
            bridge.findClass {
                matcher {
                    usingStrings(
                        "onReceiveHciEvent hciEventInfo ",
                        "display balance",
                        "toggleUIInFlipDevice"
                    )
                }
            }.firstOrNull()
        }.getOrNull()

        if (switchFragment != null) {
            out[K_SWITCH_FRAGMENT_CLASS] = switchFragment.name

            switchFragment.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_VIEW, T_BUNDLE) &&
                    m.returnTypeName == "void"
            }?.let { out[K_SWITCH_ON_VIEW_CREATED] = formatMethod(it) }

            val updateBalance = switchFragment.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf("boolean") &&
                    m.returnTypeName == "void" &&
                    m.usingStrings.contains("display balance")
            }
            updateBalance?.let { out[K_SWITCH_UPDATE_BALANCE] = formatMethod(it) }

            val toggleFlipUi = switchFragment.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramCount == 0 &&
                    m.returnTypeName == "void" &&
                    m.usingStrings.contains("toggleUIInFlipDevice")
            }
            toggleFlipUi?.let { out[K_SWITCH_TOGGLE_FLIP_UI] = formatMethod(it) }

            val showHciResult = switchFragment.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(CLASS_HCI_EVENT_INFO) &&
                    m.returnTypeName == "void" &&
                    m.usingStrings.any { s -> s.contains("onReceiveHciEvent hciEventInfo") }
            } ?: switchFragment.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(CLASS_HCI_EVENT_INFO) &&
                    m.returnTypeName == "void"
            }
            showHciResult?.let { out[K_SWITCH_SHOW_HCI_RESULT] = formatMethod(it) }

            switchFragment.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CARD_INFO) &&
                    m.returnTypeName == "void" &&
                    m.usingStrings.contains("com.miui.tsmclient.action.CARD_ACTIVATE")
            }?.let { out[K_SWITCH_ACTIVATE_CARD] = formatMethod(it) }

            switchFragment.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramCount == 0 &&
                    m.returnTypeName == "boolean" &&
                    m.invokes.any { inv ->
                        inv.className == T_CARD_INFO && inv.methodName == "isSecure"
                    }
            }?.let { out[K_SWITCH_REQUIRES_FP] = formatMethod(it) }

            // CardStackLayout.isPoppedUp() invoked by updateBalance(boolean)
            val cardStackIsPoppedUp = updateBalance?.invokes?.firstOrNull { inv ->
                inv.className == CLASS_CARD_STACK_LAYOUT &&
                    inv.paramCount == 0 &&
                    inv.returnTypeName == "boolean"
            }
            cardStackIsPoppedUp?.let { out[K_CARD_STACK_IS_POPPED_UP] = formatMethod(it) }

            // fadeInView(View) invoked by updateBalance(boolean)
            val fadeInView = updateBalance?.invokes?.firstOrNull { inv ->
                inv.className == switchFragment.name &&
                    inv.paramTypeNames == listOf(T_VIEW) &&
                    inv.returnTypeName == "void"
            }
            fadeInView?.let { out[K_SWITCH_FADE_IN_VIEW] = formatMethod(it) }

            // repositionSwipeResources(View) - private (View)->void calling getResources() and post()
            switchFragment.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    Modifier.isPrivate(m.modifiers) &&
                    m.paramTypeNames == listOf(T_VIEW) &&
                    m.returnTypeName == "void" &&
                    m.methodName != fadeInView?.methodName &&
                    m.invokes.any { inv -> inv.methodName == "getResources" } &&
                    m.invokes.any { inv -> inv.methodName == "post" }
            }?.let { out[K_SWITCH_REPOSITION_SWIPE_RES] = formatMethod(it) }

            // repositionFingerLayer() - invoked by (View, Resources)->void helper, or posts on FingerLayer without getResources()
            val repositionFingerLayer = switchFragment.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_VIEW, "android.content.res.Resources") &&
                    m.returnTypeName == "void"
            }?.invokes?.firstOrNull { inv ->
                inv.className == switchFragment.name &&
                    inv.paramCount == 0 &&
                    inv.returnTypeName == "void"
            } ?: switchFragment.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramCount == 0 &&
                    m.returnTypeName == "void" &&
                    m.usingFields.any { uf -> uf.field.typeName == CLASS_FINGER_LAYER } &&
                    m.invokes.any { inv -> inv.methodName == "post" } &&
                    m.invokes.any { inv -> inv.methodName == "setVisibility" } &&
                    m.invokes.none { inv -> inv.methodName == "getResources" }
            }
            repositionFingerLayer?.let { out[K_SWITCH_REPOSITION_FINGER_LAYER] = formatMethod(it) }

            // isFlipTinyScreen() declared on SwitchCardFragment superclass hierarchy invoking isFlipDeviceTinyScreen()
            var flipMethod: MethodData? = null
            var curSuper: ClassData? = switchFragment
            while (curSuper != null && flipMethod == null) {
                flipMethod = curSuper.methods.firstOrNull { m ->
                    !Modifier.isStatic(m.modifiers) &&
                        m.paramCount == 0 &&
                        m.returnTypeName == "boolean" &&
                        m.invokes.any { inv -> inv.methodName == "isFlipDeviceTinyScreen" }
                }
                curSuper = curSuper.superClass
            }
            flipMethod?.let { out[K_SWITCH_IS_FLIP_TINY] = formatMethod(it) }

            // showingResult boolean field - read when putting "afterTransaction" into INIT_SE_CARDS Intent
            switchFragment.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.usingStrings.contains("afterTransaction") &&
                    m.usingStrings.contains("com.miui.tsmclient.action.INIT_SE_CARDS")
            }?.usingFields?.firstOrNull { uf ->
                uf.field.className == switchFragment.name && uf.field.typeName == "boolean"
            }?.field?.let { out[K_SWITCH_SHOWING_RESULT_FIELD] = formatField(it) }

            // payingFlag boolean field - read in SwitchCardFragment.F(StackItem) which invokes CardStackAdapter.updateItem
            switchFragment.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.paramCount == 1 &&
                    m.returnTypeName == "void" &&
                    m.invokes.any { inv ->
                        inv.className == CLASS_CARD_STACK_ADAPTER && inv.methodName == "updateItem"
                    }
            }?.usingFields?.firstOrNull { uf ->
                uf.field.className == switchFragment.name && uf.field.typeName == "boolean"
            }?.field?.let { out[K_SWITCH_PAYING_FLAG_FIELD] = formatField(it) }

            // Recharge button OnValidClickListener inner class (contains nested callback with door_card_authenticate_key_flag)
            resolveRechargeClickListener(bridge, switchFragment, out)
        } else {
            module.log(Log.WARN, MiPayHceModule.TAG, "DexKit: SwitchCardFragment not found")
        }

        // Optional: SwitchCardBlurManager
        val blurManager = runCatching {
            bridge.findClass {
                matcher {
                    usingStrings("tsmclient-mask", "switch_card_background")
                }
            }.firstOrNull()
        }.getOrNull()

        if (blurManager != null) {
            out[K_BLUR_MANAGER_CLASS] = blurManager.name
            blurManager.methods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.paramCount == 0 &&
                    m.returnTypeName == blurManager.name
            }?.let { out[K_BLUR_MANAGER_GET_INSTANCE] = formatMethod(it) }

            val blurApplyMethod = blurManager.methods.firstOrNull { m ->
                Modifier.isPublic(m.modifiers) &&
                    !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT, T_VIEW) &&
                    m.returnTypeName == "void"
            }?.also { out[K_BLUR_MANAGER_APPLY] = formatMethod(it) }

            if (switchFragment != null) {
                switchFragment.methods.firstOrNull { m ->
                    !Modifier.isStatic(m.modifiers) &&
                        m.paramCount == 0 &&
                        m.returnTypeName == blurManager.name
                }?.let { out[K_FRAGMENT_GET_BLUR_MANAGER] = formatMethod(it) }

                if (blurApplyMethod != null) {
                    switchFragment.methods.firstOrNull { m ->
                        !Modifier.isStatic(m.modifiers) &&
                            m.paramTypeNames == listOf(T_VIEW) &&
                            m.returnTypeName == "void" &&
                            m.invokes.any { it.className == blurManager.name && it.name == blurApplyMethod.name }
                    }?.let { out[K_FRAGMENT_APPLY_BLUR] = formatMethod(it) }
                }
            }
        }

        return switchFragment
    }

    fun hydrate(
        classLoader: ClassLoader,
        map: Map<String, String>
    ): HyperOsWalletSchema.QuickSwipeSymbols {
        val fragmentClass = resolveClass(classLoader, map[K_SWITCH_FRAGMENT_CLASS])
        val cardInfoClass = ReflectionMatcher.loadClassOrNull(classLoader, T_CARD_INFO)
        val adapterClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_CARD_STACK_ADAPTER)
        val cardStackClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_CARD_STACK_LAYOUT)
        val slideViewClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_SLIDE_VIEW)

        // Infer StackItem class structurally from CardStackAdapter.updateItem(StackItem) or getItem(int)
        val stackItemClass = adapterClass?.let { adapter ->
            ReflectionMatcher.findMethodByNameAndParamCount(adapter, "updateItem", 1, includeSuperclasses = false)
                ?.parameterTypes?.firstOrNull()
                ?: ReflectionMatcher.findMethodBySignature(
                    clazz = adapter,
                    paramTypes = listOf(Int::class.javaPrimitiveType!!),
                    exactParams = true,
                    name = "getItem",
                    includeSuperclasses = false
                )?.returnType?.takeIf { it != Any::class.java }
        }

        val stackItemCardGetter = if (stackItemClass != null && cardInfoClass != null) {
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

        val stackItemCardField = if (stackItemClass != null && cardInfoClass != null) {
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

        // StackItemList extends ArrayList<StackItem> and declares getCardInfoPosition(CardInfo)
        val stackListField = fragmentClass?.let { cls ->
            ReflectionMatcher.findField(cls, includeSuperclasses = false) { f ->
                !Modifier.isStatic(f.modifiers) &&
                    List::class.java.isAssignableFrom(f.type) &&
                    ReflectionMatcher.findMethodByNameAndParamCount(
                        f.type,
                        "getCardInfoPosition",
                        1,
                        includeSuperclasses = false
                    ) != null
            } ?: stackItemClass?.let { itemCls ->
                ReflectionMatcher.findListFieldByElementType(
                    clazz = cls,
                    elementType = itemCls,
                    isStatic = false,
                    includeSuperclasses = false
                )
            }
        }

        val cardStackViewField = if (fragmentClass != null && cardStackClass != null) {
            ReflectionMatcher.findFieldByType(
                clazz = fragmentClass,
                fieldType = cardStackClass,
                exact = true,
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
                exact = true,
                isStatic = false,
                includeSuperclasses = false
            )
        } else {
            null
        }

        val cardStackIsPoppedUp = resolveMethod(classLoader, map[K_CARD_STACK_IS_POPPED_UP])
            ?: cardStackClass?.let { cls ->
                ReflectionMatcher.findMethod(cls, includeSuperclasses = false) { m ->
                    Modifier.isPublic(m.modifiers) &&
                        !Modifier.isStatic(m.modifiers) &&
                        m.parameterCount == 0 &&
                        m.returnType == Boolean::class.javaPrimitiveType
                }
            }

        val activateCard = resolveMethod(classLoader, map[K_SWITCH_ACTIVATE_CARD])
            ?: if (fragmentClass != null && cardInfoClass != null) {
                ReflectionMatcher.findMethod(fragmentClass, includeSuperclasses = false) { m ->
                    Modifier.isPrivate(m.modifiers) &&
                        !Modifier.isStatic(m.modifiers) &&
                        m.returnType == Void.TYPE &&
                        m.parameterCount == 1 &&
                        m.parameterTypes[0] == cardInfoClass
                }
            } else {
                null
            }

        return HyperOsWalletSchema.QuickSwipeSymbols(
            switchCardFragmentClass = fragmentClass,
            stackItemClass = stackItemClass,
            stackItemCardGetter = stackItemCardGetter,
            stackItemCardField = stackItemCardField,
            activeStackItemField = activeStackItemField,
            stackListField = stackListField,
            cardStackViewField = cardStackViewField,
            topSlideViewField = topSlideViewField,
            cardStackIsPoppedUp = cardStackIsPoppedUp,
            requiresFingerprint = resolveMethod(classLoader, map[K_SWITCH_REQUIRES_FP]),
            activateCard = activateCard,
            onViewCreated = resolveMethod(classLoader, map[K_SWITCH_ON_VIEW_CREATED]),
            updateBalance = resolveMethod(classLoader, map[K_SWITCH_UPDATE_BALANCE]),
            toggleFlipUi = resolveMethod(classLoader, map[K_SWITCH_TOGGLE_FLIP_UI]),
            isFlipTinyScreen = resolveMethod(classLoader, map[K_SWITCH_IS_FLIP_TINY]),
            fadeInView = resolveMethod(classLoader, map[K_SWITCH_FADE_IN_VIEW]),
            repositionFingerLayer = resolveMethod(classLoader, map[K_SWITCH_REPOSITION_FINGER_LAYER]),
            repositionSwipeResources = resolveMethod(classLoader, map[K_SWITCH_REPOSITION_SWIPE_RES]),
            showHciResult = resolveMethod(classLoader, map[K_SWITCH_SHOW_HCI_RESULT]),
            showingResultField = resolveField(classLoader, map[K_SWITCH_SHOWING_RESULT_FIELD]),
            payingFlagField = resolveField(classLoader, map[K_SWITCH_PAYING_FLAG_FIELD]),
            rechargeClickListenerClass = resolveClass(classLoader, map[K_RECHARGE_LISTENER_CLASS]),
            rechargeOnValidClick = resolveMethod(classLoader, map[K_RECHARGE_ON_VALID_CLICK]),
            blurManagerClass = resolveClass(classLoader, map[K_BLUR_MANAGER_CLASS]),
            blurManagerGetInstance = resolveMethod(classLoader, map[K_BLUR_MANAGER_GET_INSTANCE]),
            blurManagerApply = resolveMethod(classLoader, map[K_BLUR_MANAGER_APPLY]),
            fragmentApplyBlur = resolveMethod(classLoader, map[K_FRAGMENT_APPLY_BLUR]),
            fragmentGetBlurManager = resolveMethod(classLoader, map[K_FRAGMENT_GET_BLUR_MANAGER])
        )
    }

    private fun resolveRechargeClickListener(
        bridge: DexKitBridge,
        switchFragment: ClassData,
        out: MutableMap<String, String>
    ) {
        val outerPrefix = "${switchFragment.name}$"
        val innerCallback = runCatching {
            bridge.findClass {
                matcher {
                    usingStrings("door_card_authenticate_key_flag", "removeTaskForRootActivity")
                }
            }.firstOrNull { it.name.startsWith(outerPrefix) }
        }.getOrNull() ?: return

        val listenerClass = innerCallback.fields
            .firstOrNull { f -> f.typeName.startsWith(outerPrefix) }
            ?.type
            ?: run {
                // Fallback: derive outer class name from innerCallback name (e.g. X$h$a -> X$h)
                val lastDollar = innerCallback.name.lastIndexOf('$')
                if (lastDollar > switchFragment.name.length) {
                    bridge.getClassData(innerCallback.name.substring(0, lastDollar))
                } else {
                    null
                }
            }
            ?: return

        out[K_RECHARGE_LISTENER_CLASS] = listenerClass.name
        listenerClass.methods.firstOrNull { m ->
            !Modifier.isStatic(m.modifiers) &&
                m.isMethod &&
                m.paramTypeNames == listOf(T_VIEW) &&
                m.returnTypeName == "void" &&
                m.methodName != "onClick"
        }?.let { out[K_RECHARGE_ON_VALID_CLICK] = formatMethod(it) }
    }
}
