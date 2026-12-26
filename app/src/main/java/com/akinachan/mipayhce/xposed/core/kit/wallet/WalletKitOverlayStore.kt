package com.akinachan.mipayhce.xposed.core.kit.wallet

import com.akinachan.mipayhce.xposed.core.port.BalanceOverlayData
import java.util.concurrent.ConcurrentHashMap

/**
 * Volatile, strictly in-memory overlay store for MiPayHCE Kit balance and recharge button state.
 * Never persisted to disk.
 */
internal class WalletKitOverlayStore {

    private val overlays = ConcurrentHashMap<String, BalanceOverlayData>()

    fun get(cardId: String?): BalanceOverlayData? {
        if (cardId.isNullOrEmpty()) return null
        return overlays[cardId]
    }

    fun snapshot(): Map<String, BalanceOverlayData> = HashMap(overlays)

    fun update(
        cardId: String,
        showBalance: Boolean,
        balanceFen: Long,
        showRechargeButton: Boolean
    ) {
        if (showBalance) {
            overlays[cardId] = BalanceOverlayData(
                balanceFen = balanceFen,
                showRechargeButton = showRechargeButton
            )
        } else {
            overlays.remove(cardId)
        }
    }

    fun replaceAll(entries: Map<String, BalanceOverlayData>) {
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
