package com.akinachan.mipayhce.xposed.adapter.hyperos.resolve

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Runtime-resolved symbol table for HyperOS TSM (`com.miui.tsmclient`).
 *
 * All obfuscated classes, methods, and fields are resolved dynamically via DexKit + structural
 * reflection and cached per APK fingerprint. Optional features (BlurManager, IslandManager,
 * SimpleCardSwipingNotificationUtils, Geofence) remain nullable and degrade gracefully.
 */
internal data class HyperOsWalletSchema(
    val daemon: DaemonSymbols,
    val orphan: OrphanSymbols,
    val quickSwipe: QuickSwipeSymbols,
    val notification: NotificationSymbols,
    val hci: HciSymbols
) {
    data class DaemonSymbols(
        val activateRecordClass: Class<*>? = null,
        val activateRecordGetInstance: Method? = null,
        val activateRecordGetAid: Method? = null,
        val activateRecordSave: Method? = null,
        val activateRecordClear: Method? = null,
        val daemonBinderClass: Class<*>? = null,
        val daemonBinderContextField: Field? = null,
        val daemonActivateCard: Method? = null,
        val daemonActivateIntent: Method? = null,
        val daemonInitSeCards: Method? = null,
        val daemonDeactivateCurrent: Method? = null,
        val daemonDeactivateByAid: Method? = null,
        val nfcEventMonitorHasCard: Method? = null,
        val daemonServiceInitSeCards: Method? = null
    )

    data class OrphanSymbols(
        val fenceMapClass: Class<*>? = null,
        val fenceMapLoad: Method? = null,
        val fenceMapField: Field? = null,
        val geofencingClientClass: Class<*>? = null,
        val geofencingClientGetInstance: Method? = null,
        val geofencingClientRemoveByAid: Method? = null,
        val prefUtilClass: Class<*>? = null,
        val prefGetRfData: Method? = null,
        val prefSaveRfData: Method? = null,
        val prefGetString: Method? = null,
        val prefRemoveKey: Method? = null
    )

    data class QuickSwipeSymbols(
        val switchCardFragmentClass: Class<*>? = null,
        val stackItemClass: Class<*>? = null,
        val stackItemCardGetter: Method? = null,
        val stackItemCardField: Field? = null,
        val activeStackItemField: Field? = null,
        val stackListField: Field? = null,
        val cardStackViewField: Field? = null,
        val topSlideViewField: Field? = null,
        val cardStackIsPoppedUp: Method? = null,
        val requiresFingerprint: Method? = null,
        val activateCard: Method? = null,
        val onViewCreated: Method? = null,
        val updateBalance: Method? = null,
        val toggleFlipUi: Method? = null,
        val isFlipTinyScreen: Method? = null,
        val fadeInView: Method? = null,
        val repositionFingerLayer: Method? = null,
        val repositionSwipeResources: Method? = null,
        val showHciResult: Method? = null,
        val showingResultField: Field? = null,
        val payingFlagField: Field? = null,
        val rechargeClickListenerClass: Class<*>? = null,
        val rechargeOnValidClick: Method? = null,
        val blurManagerClass: Class<*>? = null,
        val blurManagerGetInstance: Method? = null,
        val blurManagerApply: Method? = null,
        val fragmentApplyBlur: Method? = null,
        val fragmentGetBlurManager: Method? = null
    )

    data class NotificationSymbols(
        val simpleSwipeUtilClass: Class<*>? = null,
        val simpleSwipeLoadIcon: Method? = null,
        val simpleSwipeCallbackOnSuccess: Method? = null,
        val simpleSwipePreload: Method? = null,
        val simpleSwipeShow: Method? = null,
        val simpleSwipeTitle: Method? = null,
        val simpleSwipeSubtitle: Method? = null,
        val simpleSwipeRemoteViews: Method? = null,
        val islandManagerIsAvailable: Method? = null
    )

    data class HciSymbols(
        val hciEventInfoClass: Class<*>? = null,
        val hciTypeEnumClass: Class<*>? = null,
        val hciNonTransactionEnum: Any? = null,
        val hciFiveArgCtor: Constructor<*>? = null,
        val hciTwoArgCtor: Constructor<*>? = null,
        val hciTypeField: Field? = null,
        val hciIsSuccessField: Field? = null,
        val hciSetSuccess: Method? = null,
        val hciIsSuccess: Method? = null,
        val hciSetExtra: Method? = null,
        val hciGetExtra: Method? = null,
        val hciGetAid: Method? = null,
        val hciAidField: Field? = null,
        val hciDescriptionField: Field? = null,
        val hciGetDescription: Method? = null,
        val hciSetDescription: Method? = null,
        val uploadHciEventMethod: Method? = null
    )

    companion object {
        val EMPTY = HyperOsWalletSchema(
            daemon = DaemonSymbols(),
            orphan = OrphanSymbols(),
            quickSwipe = QuickSwipeSymbols(),
            notification = NotificationSymbols(),
            hci = HciSymbols()
        )
    }
}
