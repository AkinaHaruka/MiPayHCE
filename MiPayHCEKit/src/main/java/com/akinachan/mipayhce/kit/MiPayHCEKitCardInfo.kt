package com.akinachan.mipayhce.kit

import android.os.Bundle

data class MiPayHCEKitCardInfo(
    val cardId: String,
    val cardName: String,
    val packageName: String,
    val serviceClassName: String,
    val isExtended: Boolean,
    val rawCardId: String,
    val enabled: Boolean
) {
    val serviceKey: String
        get() = "$packageName/$serviceClassName"

    fun toBundle(): Bundle = Bundle().apply {
        putString(KEY_CARD_ID, cardId)
        putString(KEY_CARD_NAME, cardName)
        putString(KEY_PACKAGE_NAME, packageName)
        putString(KEY_SERVICE_CLASS_NAME, serviceClassName)
        putBoolean(KEY_IS_EXTENDED, isExtended)
        putString(KEY_RAW_CARD_ID, rawCardId)
        putBoolean(KEY_ENABLED, enabled)
    }

    companion object {
        const val KEY_CARD_ID = "card_id"
        const val KEY_CARD_NAME = "card_name"
        const val KEY_PACKAGE_NAME = "package_name"
        const val KEY_SERVICE_CLASS_NAME = "service_class_name"
        const val KEY_IS_EXTENDED = "is_extended"
        const val KEY_RAW_CARD_ID = "raw_card_id"
        const val KEY_ENABLED = "enabled"

        fun fromBundle(bundle: Bundle?): MiPayHCEKitCardInfo? {
            if (bundle == null) return null
            val cardId = bundle.getString(KEY_CARD_ID)?.takeIf { it.isNotBlank() } ?: return null
            val packageName = bundle.getString(KEY_PACKAGE_NAME)?.takeIf { it.isNotBlank() } ?: return null
            val serviceClassName = bundle.getString(KEY_SERVICE_CLASS_NAME)?.takeIf { it.isNotBlank() } ?: return null
            return MiPayHCEKitCardInfo(
                cardId = cardId,
                cardName = bundle.getString(KEY_CARD_NAME).orEmpty(),
                packageName = packageName,
                serviceClassName = serviceClassName,
                isExtended = bundle.getBoolean(KEY_IS_EXTENDED, false),
                rawCardId = bundle.getString(KEY_RAW_CARD_ID).orEmpty(),
                enabled = bundle.getBoolean(KEY_ENABLED, false)
            )
        }
    }
}
