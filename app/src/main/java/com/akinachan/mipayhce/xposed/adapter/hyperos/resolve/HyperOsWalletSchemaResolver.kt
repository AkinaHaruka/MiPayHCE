package com.akinachan.mipayhce.xposed.adapter.hyperos.resolve

import android.content.Context
import android.graphics.drawable.Icon
import android.location.Location
import android.os.Bundle
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.dexkit.DexKitLoader
import com.akinachan.mipayhce.xposed.common.dexkit.DexSymbolCache
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.ClassData
import org.luckypray.dexkit.result.FieldData
import org.luckypray.dexkit.result.MethodData
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single-pass DexKit + structural reflection resolver for [HyperOsWalletSchema].
 *
 * Uses [DexSymbolCache] keyed by APK fingerprint so subsequent launches skip DexKit scanning.
 */
internal class HyperOsWalletSchemaResolver(private val module: XposedModule) {

    private val cache = DexSymbolCache(
        cacheNamespace = CACHE_NAMESPACE,
        schemaVersion = SCHEMA_VERSION,
        packageName = SharedConstants.PKG_TSM_CLIENT,
        module = module,
        tag = MiPayHceModule.TAG
    )

    private val flushedToDisk = AtomicBoolean(false)

    @Volatile
    private var resolvedSchema: HyperOsWalletSchema? = null

    fun resolve(classLoader: ClassLoader, context: Context? = null): HyperOsWalletSchema {
        resolvedSchema?.let { return it }
        synchronized(this) {
            resolvedSchema?.let { return it }

            val startMs = System.currentTimeMillis()
            val apkPath = DexKitLoader.resolveApkPath(classLoader, context)
            val descriptors = cache.getOrResolve(
                apkPath = apkPath,
                context = context,
                validate = { map ->
                    map.containsKey(K_DAEMON_BINDER_CLASS) || map.containsKey(K_SWITCH_FRAGMENT_CLASS)
                }
            ) {
                scanWithDexKit(classLoader, apkPath, context)
            }

            if (descriptors == null) {
                module.log(
                    Log.ERROR,
                    MiPayHceModule.TAG,
                    "HyperOsWalletSchemaResolver: DexKit scan unavailable; falling back to structural reflection only"
                )
            }

            val schema = hydrateSchema(classLoader, descriptors.orEmpty())
            resolvedSchema = schema

            val elapsed = System.currentTimeMillis() - startMs
            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "HyperOsWalletSchema resolved in ${elapsed}ms " +
                    "(descriptors=${descriptors?.size ?: 0}, " +
                    "switchFragment=${schema.quickSwipe.switchCardFragmentClass?.name}, " +
                    "daemonBinder=${schema.daemon.daemonBinderClass?.name}, " +
                    "simpleSwipe=${schema.notification.simpleSwipeUtilClass?.name}, " +
                    "blur=${schema.quickSwipe.blurManagerClass?.name})"
            )
            return schema
        }
    }

    fun flushCacheToDisk(context: Context) {
        if (flushedToDisk.compareAndSet(false, true)) {
            cache.flushToDisk(context)
        }
    }

    // -------------------------------------------------------------------------
    // Phase A: Single-pass DexKit scan -> descriptor map
    // -------------------------------------------------------------------------

    private fun scanWithDexKit(
        classLoader: ClassLoader,
        apkPath: String?,
        context: Context?
    ): Map<String, String>? {
        val block: (DexKitBridge) -> Map<String, String> = { bridge ->
            val out = LinkedHashMap<String, String>(64)
            scanDaemonSymbols(bridge, out)
            scanOrphanSymbols(bridge, out)
            val switchFragment = scanSwitchCardAndBlurSymbols(bridge, out)
            val simpleSwipeSubtitle = scanNotificationSymbols(bridge, out)
            scanHciSymbols(bridge, switchFragment, simpleSwipeSubtitle, out)
            out
        }

        return if (!apkPath.isNullOrBlank()) {
            DexKitLoader.withBridge(apkPath, module, MiPayHceModule.TAG, block)
        } else {
            DexKitLoader.withBridge(classLoader, context, module, MiPayHceModule.TAG, block = block)
        }
    }

    private fun scanDaemonSymbols(bridge: DexKitBridge, out: MutableMap<String, String>) {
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

    private fun scanOrphanSymbols(bridge: DexKitBridge, out: MutableMap<String, String>) {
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

    private fun scanSwitchCardAndBlurSymbols(
        bridge: DexKitBridge,
        out: MutableMap<String, String>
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

            blurManager.methods.firstOrNull { m ->
                Modifier.isPublic(m.modifiers) &&
                    !Modifier.isStatic(m.modifiers) &&
                    m.paramTypeNames == listOf(T_CONTEXT, T_VIEW) &&
                    m.returnTypeName == "void"
            }?.let { out[K_BLUR_MANAGER_APPLY] = formatMethod(it) }
        }

        return switchFragment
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

    private fun scanNotificationSymbols(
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

    private fun scanHciSymbols(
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

    // -------------------------------------------------------------------------
    // Phase B: Hydrate reflection handles from cached descriptors + structural reflection
    // -------------------------------------------------------------------------

    private fun hydrateSchema(
        classLoader: ClassLoader,
        map: Map<String, String>
    ): HyperOsWalletSchema {
        return HyperOsWalletSchema(
            daemon = hydrateDaemon(classLoader, map),
            orphan = hydrateOrphan(classLoader, map),
            quickSwipe = hydrateQuickSwipe(classLoader, map),
            notification = hydrateNotification(classLoader, map),
            hci = hydrateHci(classLoader, map)
        )
    }

    private fun hydrateDaemon(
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

    private fun hydrateOrphan(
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

    private fun hydrateQuickSwipe(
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
            blurManagerApply = resolveMethod(classLoader, map[K_BLUR_MANAGER_APPLY])
        )
    }

    private fun hydrateNotification(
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

    private fun hydrateHci(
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

    // -------------------------------------------------------------------------
    // Formatting & hydration helpers
    // -------------------------------------------------------------------------

    private fun formatMethod(m: MethodData): String =
        DexSymbolCache.formatMethodDescriptor(m.className, m.methodName, m.methodSign)

    private fun formatField(f: FieldData): String =
        DexSymbolCache.formatFieldDescriptor(f.className, f.fieldName, f.typeSign)

    private fun resolveClass(classLoader: ClassLoader, desc: String?): Class<*>? =
        desc?.let { DexSymbolCache.resolveClass(classLoader, it) }

    private fun resolveMethod(classLoader: ClassLoader, desc: String?): Method? =
        desc?.let { DexSymbolCache.resolveMethod(classLoader, it) }

    private fun resolveField(classLoader: ClassLoader, desc: String?): Field? =
        desc?.let { DexSymbolCache.resolveField(classLoader, it) }

    companion object {
        private const val CACHE_NAMESPACE = "hyperos_wallet"
        private const val SCHEMA_VERSION = 1

        // Stable public anchor types
        private const val T_CONTEXT = "android.content.Context"
        private const val T_INTENT = "android.content.Intent"
        private const val T_BUNDLE = "android.os.Bundle"
        private const val T_STRING = "java.lang.String"
        private const val T_VIEW = "android.view.View"
        private const val T_ICON = "android.graphics.drawable.Icon"
        private const val T_REMOTE_VIEWS = "android.widget.RemoteViews"
        private const val T_CARD_INFO = "com.miui.tsmclient.entity.CardInfo"
        private const val T_RF_CARD_CACHE_DATA = "com.miui.tsmclient.entity.RfCardCacheData"

        private const val CLASS_DAEMON_SERVICE = "com.miui.tsmclient.service.DaemonService"
        private const val CLASS_NFC_EVENT_MONITOR_SERVICE = "com.miui.tsmclient.service.NfcEventMonitorService"
        private const val CLASS_CARD_STACK_LAYOUT = "com.miui.tsmclient.ui.quick.CardStackLayout"
        private const val CLASS_CARD_STACK_ADAPTER = "com.miui.tsmclient.ui.quick.CardStackAdapter"
        private const val CLASS_SLIDE_VIEW = "com.miui.tsmclient.ui.widget.SlideView"
        private const val CLASS_FINGER_LAYER = "com.miui.tsmclient.ui.widget.FingerLayer"
        private const val CLASS_HCI_EVENT_INFO = "com.miui.tsmclient.hcievent.HciEventInfo"
        private const val CLASS_UPLOAD_HCI_WORKER = "com.miui.tsmclient.worker.UploadHciEventWorker"

        // Cache keys
        private const val K_ACTIVATE_RECORD_CLASS = "daemon.activateRecord.class"
        private const val K_ACTIVATE_RECORD_GET_INSTANCE = "daemon.activateRecord.getInstance"
        private const val K_ACTIVATE_RECORD_GET_AID = "daemon.activateRecord.getAid"
        private const val K_ACTIVATE_RECORD_SAVE = "daemon.activateRecord.save"
        private const val K_ACTIVATE_RECORD_CLEAR = "daemon.activateRecord.clear"
        private const val K_DAEMON_BINDER_CLASS = "daemon.binder.class"
        private const val K_DAEMON_ACTIVATE_CARD = "daemon.binder.activateCard"
        private const val K_DAEMON_ACTIVATE_INTENT = "daemon.binder.activateIntent"
        private const val K_DAEMON_INIT_SE_CARDS = "daemon.binder.initSeCards"
        private const val K_DAEMON_DEACTIVATE_CURRENT = "daemon.binder.deactivateCurrent"
        private const val K_DAEMON_DEACTIVATE_BY_AID = "daemon.binder.deactivateByAid"
        private const val K_NFC_MONITOR_HAS_CARD = "daemon.nfcMonitor.hasCard"
        private const val K_DAEMON_SERVICE_INIT_SE_CARDS = "daemon.service.initSeCards"

        private const val K_FENCE_MAP_CLASS = "orphan.fenceMap.class"
        private const val K_FENCE_MAP_LOAD = "orphan.fenceMap.load"
        private const val K_GEO_CLIENT_CLASS = "orphan.geoClient.class"
        private const val K_GEO_CLIENT_GET_INSTANCE = "orphan.geoClient.getInstance"
        private const val K_GEO_CLIENT_REMOVE_BY_AID = "orphan.geoClient.removeByAid"
        private const val K_PREF_UTIL_CLASS = "orphan.prefUtil.class"
        private const val K_PREF_GET_RF_DATA = "orphan.prefUtil.getRfData"
        private const val K_PREF_SAVE_RF_DATA = "orphan.prefUtil.saveRfData"
        private const val K_PREF_GET_STRING = "orphan.prefUtil.getString"
        private const val K_PREF_REMOVE_KEY = "orphan.prefUtil.removeKey"

        private const val K_SWITCH_FRAGMENT_CLASS = "quick.switchFragment.class"
        private const val K_SWITCH_ON_VIEW_CREATED = "quick.switchFragment.onViewCreated"
        private const val K_SWITCH_UPDATE_BALANCE = "quick.switchFragment.updateBalance"
        private const val K_SWITCH_TOGGLE_FLIP_UI = "quick.switchFragment.toggleFlipUi"
        private const val K_SWITCH_SHOW_HCI_RESULT = "quick.switchFragment.showHciResult"
        private const val K_SWITCH_ACTIVATE_CARD = "quick.switchFragment.activateCard"
        private const val K_SWITCH_REQUIRES_FP = "quick.switchFragment.requiresFingerprint"
        private const val K_SWITCH_FADE_IN_VIEW = "quick.switchFragment.fadeInView"
        private const val K_SWITCH_REPOSITION_SWIPE_RES = "quick.switchFragment.repositionSwipeResources"
        private const val K_SWITCH_REPOSITION_FINGER_LAYER = "quick.switchFragment.repositionFingerLayer"
        private const val K_SWITCH_IS_FLIP_TINY = "quick.switchFragment.isFlipTinyScreen"
        private const val K_SWITCH_SHOWING_RESULT_FIELD = "quick.switchFragment.showingResultField"
        private const val K_SWITCH_PAYING_FLAG_FIELD = "quick.switchFragment.payingFlagField"
        private const val K_CARD_STACK_IS_POPPED_UP = "quick.cardStack.isPoppedUp"
        private const val K_RECHARGE_LISTENER_CLASS = "quick.rechargeListener.class"
        private const val K_RECHARGE_ON_VALID_CLICK = "quick.rechargeListener.onValidClick"
        private const val K_BLUR_MANAGER_CLASS = "quick.blurManager.class"
        private const val K_BLUR_MANAGER_GET_INSTANCE = "quick.blurManager.getInstance"
        private const val K_BLUR_MANAGER_APPLY = "quick.blurManager.apply"

        private const val K_SIMPLE_SWIPE_CLASS = "notify.simpleSwipe.class"
        private const val K_SIMPLE_SWIPE_LOAD_ICON = "notify.simpleSwipe.loadIcon"
        private const val K_SIMPLE_SWIPE_CALLBACK_ON_SUCCESS = "notify.simpleSwipe.callbackOnSuccess"
        private const val K_SIMPLE_SWIPE_PRELOAD = "notify.simpleSwipe.preload"
        private const val K_SIMPLE_SWIPE_SHOW = "notify.simpleSwipe.show"
        private const val K_SIMPLE_SWIPE_TITLE = "notify.simpleSwipe.title"
        private const val K_SIMPLE_SWIPE_SUBTITLE = "notify.simpleSwipe.subtitle"
        private const val K_SIMPLE_SWIPE_REMOTE_VIEWS = "notify.simpleSwipe.remoteViews"
        private const val K_ISLAND_AVAILABLE = "notify.islandManager.isAvailable"

        private const val K_HCI_GET_AID = "hci.getAid"
        private const val K_HCI_AID_FIELD = "hci.aidField"
        private const val K_HCI_IS_SUCCESS = "hci.isSuccess"
        private const val K_HCI_GET_DESCRIPTION = "hci.getDescription"
        private const val K_HCI_SET_DESCRIPTION = "hci.setDescription"
        private const val K_HCI_DESCRIPTION_FIELD = "hci.descriptionField"
    }
}
