package com.akinachan.mipayhce.xposed.nfc

import com.akinachan.mipayhce.data.constants.SharedConstants

data class ActiveHceTarget(
    val packageName: String,
    val serviceName: String,
    val cardId: String,
    val cardName: String,
    val aids: List<String>,
    val customUidHex: String?,
    val customAtsHex: String? = null,
    val activatedAtMs: Long
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean {
        return nowMs - activatedAtMs > SharedConstants.ACTIVE_TARGET_TTL_MS
    }
}
