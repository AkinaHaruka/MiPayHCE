package com.akinachan.mipayhce.xposed.common.nfc.state

import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.kit.MiPayHCEKitCardId

data class ActiveHceTarget(
    val packageName: String,
    val serviceName: String,
    val cardId: String,
    val cardName: String,
    val aids: List<String>,
    val customUidHex: String?,
    val customAtsHex: String? = null,
    val enhanceAuthority: String? = null,
    val activatedAtMs: Long,
    val persistent: Boolean = false,
    val syntheticAid: String = fallbackSyntheticAid(packageName, serviceName, cardId, enhanceAuthority)
) {
    val serviceKey: String
        get() = "$packageName/$serviceName"

    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (persistent) return false
        return nowMs - activatedAtMs > SharedConstants.ACTIVE_TARGET_TTL_MS
    }

    companion object {
        fun fallbackSyntheticAid(
            packageName: String,
            serviceName: String,
            cardId: String,
            enhanceAuthority: String?
        ): String {
            return if (!enhanceAuthority.isNullOrBlank()) {
                MiPayHCEKitCardId.buildExtendedCardId("$packageName/$serviceName", cardId)
            } else {
                MiPayHCEKitCardId.buildStandardCardId(cardId)
            }
        }
    }
}
