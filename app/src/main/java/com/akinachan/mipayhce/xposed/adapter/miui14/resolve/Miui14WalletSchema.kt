package com.akinachan.mipayhce.xposed.adapter.miui14.resolve

import android.content.Context
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.dexkit.DexKitLoader
import com.akinachan.mipayhce.xposed.common.dexkit.DexSymbolCache
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method

internal data class Miui14DaemonSymbols(
    val activateRecordClass: Class<*>?,
    val activateRecordGetInstance: Method?,
    val activateRecordSave: Method?,
    val activateRecordClear: Method?,
    val activateRecordGetAid: Method?,
    val activateRecordAidField: Field?,
    val binderClass: Class<*>?,
    val binderActivateCard: Method?,
    val binderActivateCardIntent: Method?,
    val binderInitSeCards: Method?,
    val binderDeactivateCurrent: Method?,
    val binderDeactivateByAid: Method?,
    val binderContextRefField: Field?,
    val daemonInitSeCardsWithBundle: Method?,
    val nfcEventHasCardInEse: Method?
)

internal data class Miui14OrphanSymbols(
    val fenceMapClass: Class<*>?,
    val fenceMapLoad: Method?,
    val fenceMapField: Field?,
    val geofencingClientClass: Class<*>?,
    val geofencingClientGetInstance: Method?,
    val geofencingClientRemoveByAid: Method?,
    val prefUtilsClass: Class<*>?,
    val prefUtilsGetRfData: Method?,
    val prefUtilsSaveRfData: Method?,
    val prefUtilsGetString: Method?,
    val prefUtilsRemoveKey: Method?
)

internal data class Miui14HciSymbols(
    val hciEventInfoClass: Class<*>?,
    val hciTypeEnumClass: Class<*>?,
    val hciFiveArgCtor: Constructor<*>?,
    val hciTwoArgCtor: Constructor<*>?,
    val hciTypeEnumField: Field?,
    val hciSuccessField: Field?,
    val hciSetSuccess: Method?,
    val hciIsSuccess: Method?,
    val hciGetExtra: Method?,
    val hciSetExtra: Method?,
    val hciGetAid: Method?,
    val hciSetDescription: Method?,
    val hciGetDescription: Method?
)

internal data class Miui14SwitchCardSymbols(
    val fragmentClass: Class<*>?,
    val onViewCreated: Method?,
    val onDestroyView: Method?,
    val requiresFingerprint: Method?,
    val activateCard: Method?,
    val updateBalance: Method?,
    val toggleFlipUi: Method?,
    val showHciResult: Method?,
    val repositionFingerLayer: Method?,
    val repositionSwipeResources: Method?,
    val isFlipTinyScreen: Method?,
    val cardStackField: Field?,
    val topSlideViewField: Field?,
    val activeStackItemField: Field?,
    val stackListField: Field?,
    val showingResultField: Field?,
    val stackItemGetCardInfo: Method?,
    val stackItemCardInfoField: Field?,
    val cardStackIsPoppedUp: Method?
)

internal data class Miui14OptionalBlurSymbols(
    val blurManagerClass: Class<*>,
    val getInstance: Method,
    val applyBlur: Method
)

internal data class Miui14OptionalSimpleSwipeSymbols(
    val utilClass: Class<*>,
    val iconCallbackClass: Class<*>?,
    val iconCallbackOnSuccess: Method?,
    val loadIconMethod: Method?,
    val preloadCardMethod: Method?,
    val buildTitleMethod: Method?,
    val buildSubtitleMethod: Method?,
    val buildRemoteViewsMethod: Method?,
    val showNotificationMethod: Method?,
    val islandIsAvailableMethod: Method?
)

internal data class Miui14WalletSchema(
    val daemon: Miui14DaemonSymbols,
    val orphan: Miui14OrphanSymbols,
    val hci: Miui14HciSymbols,
    val switchCard: Miui14SwitchCardSymbols,
    val optionalBlur: Miui14OptionalBlurSymbols?,
    val optionalSimpleSwipe: Miui14OptionalSimpleSwipeSymbols?
)

internal class Miui14WalletSchemaResolver(private val module: XposedModule) {

    private val symbolCache = DexSymbolCache(
        cacheNamespace = CACHE_NAMESPACE,
        schemaVersion = SCHEMA_VERSION,
        packageName = SharedConstants.PKG_TSM_CLIENT,
        module = module,
        tag = MiPayHceModule.TAG
    )

    fun resolve(classLoader: ClassLoader, context: Context? = null): Miui14WalletSchema {
        val apkPath = DexKitLoader.resolveApkPath(classLoader, context)
        val cachedMap = symbolCache.getOrResolve(
            apkPath = apkPath,
            context = context,
            validate = { map ->
                map.containsKey(Miui14QuickSwipeResolver.KEY_SWITCH_CARD_CLASS) &&
                    map.containsKey(Miui14DaemonResolver.KEY_BINDER_INIT_SE_CARDS)
            },
            resolver = {
                DexKitLoader.withBridge(
                    classLoader = classLoader,
                    context = context,
                    module = module,
                    tag = MiPayHceModule.TAG
                ) { bridge ->
                    val out = LinkedHashMap<String, String>()
                    Miui14DaemonResolver.scanWithDexKit(bridge, classLoader, out, module)
                    Miui14OrphanResolver.scanWithDexKit(bridge, out, module)
                    Miui14QuickSwipeResolver.scanWithDexKit(bridge, out, module)
                    out
                }
            }
        ).orEmpty()

        module.log(
            Log.INFO,
            MiPayHceModule.TAG,
            "MIUI 14 wallet schema resolved (${cachedMap.size} DexKit entries, apk=${apkPath ?: "classloader"})"
        )

        val daemon = Miui14DaemonResolver.hydrate(classLoader, cachedMap, module)
        val orphan = Miui14OrphanResolver.hydrate(classLoader, cachedMap, module)
        val hci = Miui14QuickSwipeResolver.hydrateHci(classLoader, cachedMap, module)
        val switchCard = Miui14QuickSwipeResolver.hydrateSwitchCard(classLoader, cachedMap, module)
        val optionalBlur = Miui14QuickSwipeResolver.hydrateOptionalBlur(classLoader, cachedMap)
        val optionalSimpleSwipe = Miui14QuickSwipeResolver.hydrateOptionalSimpleSwipe(classLoader, cachedMap)

        return Miui14WalletSchema(
            daemon = daemon,
            orphan = orphan,
            hci = hci,
            switchCard = switchCard,
            optionalBlur = optionalBlur,
            optionalSimpleSwipe = optionalSimpleSwipe
        )
    }

    fun flushCacheToDisk(context: Context) {
        symbolCache.flushToDisk(context)
    }

    companion object {
        private const val CACHE_NAMESPACE = "miui14_tsm_wallet"
        private const val SCHEMA_VERSION = 1
    }
}
