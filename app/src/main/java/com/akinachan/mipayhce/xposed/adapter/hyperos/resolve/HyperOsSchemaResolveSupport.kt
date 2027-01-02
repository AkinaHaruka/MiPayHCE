package com.akinachan.mipayhce.xposed.adapter.hyperos.resolve

import com.akinachan.mipayhce.xposed.common.dexkit.DexSymbolCache
import org.luckypray.dexkit.result.FieldData
import org.luckypray.dexkit.result.MethodData
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Shared stable anchor types, cache key constants, and descriptor helpers
 * for HyperOS wallet DexKit resolution.
 */
internal object HyperOsSchemaResolveSupport {
    // Stable public anchor types
    const val T_CONTEXT = "android.content.Context"
    const val T_INTENT = "android.content.Intent"
    const val T_BUNDLE = "android.os.Bundle"
    const val T_STRING = "java.lang.String"
    const val T_VIEW = "android.view.View"
    const val T_ICON = "android.graphics.drawable.Icon"
    const val T_REMOTE_VIEWS = "android.widget.RemoteViews"
    const val T_CARD_INFO = "com.miui.tsmclient.entity.CardInfo"
    const val T_RF_CARD_CACHE_DATA = "com.miui.tsmclient.entity.RfCardCacheData"

    const val CLASS_DAEMON_SERVICE = "com.miui.tsmclient.service.DaemonService"
    const val CLASS_NFC_EVENT_MONITOR_SERVICE = "com.miui.tsmclient.service.NfcEventMonitorService"
    const val CLASS_CARD_STACK_LAYOUT = "com.miui.tsmclient.ui.quick.CardStackLayout"
    const val CLASS_CARD_STACK_ADAPTER = "com.miui.tsmclient.ui.quick.CardStackAdapter"
    const val CLASS_SLIDE_VIEW = "com.miui.tsmclient.ui.widget.SlideView"
    const val CLASS_FINGER_LAYER = "com.miui.tsmclient.ui.widget.FingerLayer"
    const val CLASS_HCI_EVENT_INFO = "com.miui.tsmclient.hcievent.HciEventInfo"
    const val CLASS_UPLOAD_HCI_WORKER = "com.miui.tsmclient.worker.UploadHciEventWorker"

    // Cache keys
    const val K_ACTIVATE_RECORD_CLASS = "daemon.activateRecord.class"
    const val K_ACTIVATE_RECORD_GET_INSTANCE = "daemon.activateRecord.getInstance"
    const val K_ACTIVATE_RECORD_GET_AID = "daemon.activateRecord.getAid"
    const val K_ACTIVATE_RECORD_SAVE = "daemon.activateRecord.save"
    const val K_ACTIVATE_RECORD_CLEAR = "daemon.activateRecord.clear"
    const val K_DAEMON_BINDER_CLASS = "daemon.binder.class"
    const val K_DAEMON_ACTIVATE_CARD = "daemon.binder.activateCard"
    const val K_DAEMON_ACTIVATE_INTENT = "daemon.binder.activateIntent"
    const val K_DAEMON_INIT_SE_CARDS = "daemon.binder.initSeCards"
    const val K_DAEMON_DEACTIVATE_CURRENT = "daemon.binder.deactivateCurrent"
    const val K_DAEMON_DEACTIVATE_BY_AID = "daemon.binder.deactivateByAid"
    const val K_NFC_MONITOR_HAS_CARD = "daemon.nfcMonitor.hasCard"
    const val K_DAEMON_SERVICE_INIT_SE_CARDS = "daemon.service.initSeCards"

    const val K_FENCE_MAP_CLASS = "orphan.fenceMap.class"
    const val K_FENCE_MAP_LOAD = "orphan.fenceMap.load"
    const val K_GEO_CLIENT_CLASS = "orphan.geoClient.class"
    const val K_GEO_CLIENT_GET_INSTANCE = "orphan.geoClient.getInstance"
    const val K_GEO_CLIENT_REMOVE_BY_AID = "orphan.geoClient.removeByAid"
    const val K_PREF_UTIL_CLASS = "orphan.prefUtil.class"
    const val K_PREF_GET_RF_DATA = "orphan.prefUtil.getRfData"
    const val K_PREF_SAVE_RF_DATA = "orphan.prefUtil.saveRfData"
    const val K_PREF_GET_STRING = "orphan.prefUtil.getString"
    const val K_PREF_REMOVE_KEY = "orphan.prefUtil.removeKey"

    const val K_SWITCH_FRAGMENT_CLASS = "quick.switchFragment.class"
    const val K_SWITCH_ON_VIEW_CREATED = "quick.switchFragment.onViewCreated"
    const val K_SWITCH_UPDATE_BALANCE = "quick.switchFragment.updateBalance"
    const val K_SWITCH_TOGGLE_FLIP_UI = "quick.switchFragment.toggleFlipUi"
    const val K_SWITCH_SHOW_HCI_RESULT = "quick.switchFragment.showHciResult"
    const val K_SWITCH_ACTIVATE_CARD = "quick.switchFragment.activateCard"
    const val K_SWITCH_REQUIRES_FP = "quick.switchFragment.requiresFingerprint"
    const val K_SWITCH_FADE_IN_VIEW = "quick.switchFragment.fadeInView"
    const val K_SWITCH_REPOSITION_SWIPE_RES = "quick.switchFragment.repositionSwipeResources"
    const val K_SWITCH_REPOSITION_FINGER_LAYER = "quick.switchFragment.repositionFingerLayer"
    const val K_SWITCH_IS_FLIP_TINY = "quick.switchFragment.isFlipTinyScreen"
    const val K_SWITCH_SHOWING_RESULT_FIELD = "quick.switchFragment.showingResultField"
    const val K_SWITCH_PAYING_FLAG_FIELD = "quick.switchFragment.payingFlagField"
    const val K_CARD_STACK_IS_POPPED_UP = "quick.cardStack.isPoppedUp"
    const val K_RECHARGE_LISTENER_CLASS = "quick.rechargeListener.class"
    const val K_RECHARGE_ON_VALID_CLICK = "quick.rechargeListener.onValidClick"
    const val K_BLUR_MANAGER_CLASS = "quick.blurManager.class"
    const val K_BLUR_MANAGER_GET_INSTANCE = "quick.blurManager.getInstance"
    const val K_BLUR_MANAGER_APPLY = "quick.blurManager.apply"
    const val K_FRAGMENT_APPLY_BLUR = "quick.switchFragment.applyBlur"
    const val K_FRAGMENT_GET_BLUR_MANAGER = "quick.switchFragment.getBlurManager"

    const val K_SIMPLE_SWIPE_CLASS = "notify.simpleSwipe.class"
    const val K_SIMPLE_SWIPE_LOAD_ICON = "notify.simpleSwipe.loadIcon"
    const val K_SIMPLE_SWIPE_CALLBACK_ON_SUCCESS = "notify.simpleSwipe.callbackOnSuccess"
    const val K_SIMPLE_SWIPE_PRELOAD = "notify.simpleSwipe.preload"
    const val K_SIMPLE_SWIPE_SHOW = "notify.simpleSwipe.show"
    const val K_SIMPLE_SWIPE_TITLE = "notify.simpleSwipe.title"
    const val K_SIMPLE_SWIPE_SUBTITLE = "notify.simpleSwipe.subtitle"
    const val K_SIMPLE_SWIPE_REMOTE_VIEWS = "notify.simpleSwipe.remoteViews"
    const val K_ISLAND_AVAILABLE = "notify.islandManager.isAvailable"

    const val K_HCI_GET_AID = "hci.getAid"
    const val K_HCI_AID_FIELD = "hci.aidField"
    const val K_HCI_IS_SUCCESS = "hci.isSuccess"
    const val K_HCI_GET_DESCRIPTION = "hci.getDescription"
    const val K_HCI_SET_DESCRIPTION = "hci.setDescription"
    const val K_HCI_DESCRIPTION_FIELD = "hci.descriptionField"

    fun formatMethod(m: MethodData): String =
        DexSymbolCache.formatMethodDescriptor(m.className, m.methodName, m.methodSign)

    fun formatField(f: FieldData): String =
        DexSymbolCache.formatFieldDescriptor(f.className, f.fieldName, f.typeSign)

    fun resolveClass(classLoader: ClassLoader, desc: String?): Class<*>? =
        desc?.let { DexSymbolCache.resolveClass(classLoader, it) }

    fun resolveMethod(classLoader: ClassLoader, desc: String?): Method? =
        desc?.let { DexSymbolCache.resolveMethod(classLoader, it) }

    fun resolveField(classLoader: ClassLoader, desc: String?): Field? =
        desc?.let { DexSymbolCache.resolveField(classLoader, it) }
}
