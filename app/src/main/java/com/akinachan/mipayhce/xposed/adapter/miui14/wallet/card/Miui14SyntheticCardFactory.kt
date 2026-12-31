package com.akinachan.mipayhce.xposed.adapter.miui14.wallet.card

import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.VirtualCardDescriptor
import io.github.libxposed.api.XposedModule

internal object Miui14SyntheticCardFactory {

    const val CARD_TYPE_MIFARE = "MIFARE_ENTRANCE"
    const val CARD_GROUP_MIFARE = 3

    // MifareCardInfo.MifareType.CARD_TYPE_ONLINE_CPU: isMiFareCard() == true, isM1Card() == false,
    // avoiding car-key conversion (type 5) and M1-only smart-select restrictions.
    private const val MIFARE_TYPE_ONLINE_CPU = 7
    private const val TECH_TYPE_ALL = 7
    private const val FINGER_AUTH_CANCEL = 1

    fun create(
        module: XposedModule,
        classLoader: ClassLoader,
        descriptor: VirtualCardDescriptor
    ): Any? {
        return try {
            val mifareClass = classLoader.loadClass("com.miui.tsmclient.entity.MifareCardInfo")
            val ctor = mifareClass.getDeclaredConstructor().apply { isAccessible = true }
            val instance = ctor.newInstance()

            ReflectUtils.setField(instance, "mAid", descriptor.cardId)
            ReflectUtils.setField(instance, "mCardName", descriptor.displayName)
            ReflectUtils.setField(instance, "mCardType", CARD_TYPE_MIFARE)
            ReflectUtils.setField(instance, "mCardGroupId", CARD_GROUP_MIFARE)
            ReflectUtils.setField(instance, "mMifareCardType", MIFARE_TYPE_ONLINE_CPU)
            ReflectUtils.setField(instance, "mApplyStatus", "ISSUED")
            ReflectUtils.setField(instance, "mHasIssue", true)
            ReflectUtils.setField(instance, "mIsKeepActivated", false)
            ReflectUtils.setField(instance, "mTechType", TECH_TYPE_ALL)
            ReflectUtils.setField(instance, "mIsSecure", descriptor.requireAuth)
            // MifareCardInfo.isSecure() returns (mFingerAuthFlag != 1)
            ReflectUtils.setField(
                instance,
                "mFingerAuthFlag",
                if (descriptor.requireAuth) 0 else FINGER_AUTH_CANCEL
            )
            ReflectUtils.setField(instance, "mCardArt", descriptor.cardId)

            // Disable all cloud/SE write, backup, download, and delete capabilities
            ReflectUtils.setField(instance, "isSupportBackup", false)
            ReflectUtils.setField(instance, "isBackedUp", false)
            ReflectUtils.setField(instance, "isDeletable", false)
            ReflectUtils.setField(instance, "isSupportDownload", false)
            ReflectUtils.setField(instance, "isSupportQueryTransRecord", false)
            ReflectUtils.setField(instance, "isSupportRecharge", false)
            ReflectUtils.setField(instance, "isCustomizable", false)
            ReflectUtils.setField(instance, "mIsSupportPersonalArt", false)

            val uiInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardUIInfo")
            val uiInfo = uiInfoClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            ReflectUtils.setField(instance, "mCardUIInfo", uiInfo)

            instance
        } catch (t: Throwable) {
            module.log(
                Log.ERROR,
                MiPayHceModule.TAG,
                "Failed to create MIUI 14 synthetic MifareCardInfo for ${descriptor.displayName}",
                t
            )
            null
        }
    }
}
