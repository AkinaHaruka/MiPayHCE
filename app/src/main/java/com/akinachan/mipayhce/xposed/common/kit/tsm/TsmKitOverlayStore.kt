package com.akinachan.mipayhce.xposed.common.kit.tsm

import java.util.concurrent.ConcurrentHashMap

internal data class CardBalanceOverlay(
    val balanceFen: Long,
    val showRechargeButton: Boolean
)

/**
 * Volatile, strictly in-memory overlay store for MiPayHCE Kit balance and recharge button state.
 * Never persisted to disk.
 */
internal class TsmKitOverlayStore {

    private val overlays = ConcurrentHashMap<String, CardBalanceOverlay>()

    fun get(cardId: String?): CardBalanceOverlay? {
        if (cardId.isNullOrEmpty()) return null
        return overlays[cardId]
    }

    fun update(
        cardId: String,
        showBalance: Boolean,
        balanceFen: Long,
        showRechargeButton: Boolean
    ) {
        if (showBalance) {
            overlays[cardId] = CardBalanceOverlay(
                balanceFen = balanceFen,
                showRechargeButton = showRechargeButton
            )
        } else {
            overlays.remove(cardId)
        }
    }

    fun replaceAll(entries: Map<String, CardBalanceOverlay>) {
        val iterator = overlays.keys.iterator()
        while (iterator.hasNext()) {
            val key = iterator.next()
            if (!entries.containsKey(key)) {
                iterator.remove()
            }
        }
        overlays.putAll(entries)
    }
}
