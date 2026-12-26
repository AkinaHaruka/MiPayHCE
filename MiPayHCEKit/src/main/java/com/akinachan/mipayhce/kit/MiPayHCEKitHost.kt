package com.akinachan.mipayhce.kit

import android.content.Intent
import android.os.RemoteException

class MiPayHCEKitHost(
    private val remote: IMiPayHCEKitHost
) {
    val isAlive: Boolean
        get() = try {
            remote.asBinder().isBinderAlive
        } catch (_: Throwable) {
            false
        }

    fun startActivity(intent: Intent): Int {
        if (intent.component == null) {
            return MiPayHCEKitConstants.RESULT_ERR_MISSING_COMPONENT
        }
        return try {
            remote.startActivity(intent)
        } catch (_: RemoteException) {
            MiPayHCEKitConstants.RESULT_ERR_REMOTE
        }
    }

    fun startService(intent: Intent, foreground: Boolean = false): Int {
        if (intent.component == null) {
            return MiPayHCEKitConstants.RESULT_ERR_MISSING_COMPONENT
        }
        return try {
            remote.startService(intent, foreground)
        } catch (_: RemoteException) {
            MiPayHCEKitConstants.RESULT_ERR_REMOTE
        }
    }

    fun showTransactionResult(
        cardId: String,
        success: Boolean,
        amountFen: Long? = null,
        message: String? = null
    ): Int {
        if (cardId.isBlank()) {
            return MiPayHCEKitConstants.RESULT_ERR_INVALID_ARGUMENT
        }
        return try {
            remote.showTransactionResult(
                cardId,
                success,
                amountFen != null,
                amountFen ?: 0L,
                message
            )
        } catch (_: RemoteException) {
            MiPayHCEKitConstants.RESULT_ERR_REMOTE
        }
    }

    fun showTransactionSuccess(
        cardId: String,
        amountFen: Long? = null,
        message: String? = null
    ): Int = showTransactionResult(
        cardId = cardId,
        success = true,
        amountFen = amountFen,
        message = message
    )

    fun showTransactionFailure(
        cardId: String,
        amountFen: Long? = null,
        message: String? = null
    ): Int = showTransactionResult(
        cardId = cardId,
        success = false,
        amountFen = amountFen,
        message = message
    )

    fun updateCardBalance(
        cardId: String,
        balanceFen: Long,
        showRechargeButton: Boolean = false
    ): Int {
        if (cardId.isBlank()) {
            return MiPayHCEKitConstants.RESULT_ERR_INVALID_ARGUMENT
        }
        return try {
            remote.updateCardBalance(cardId, true, balanceFen, showRechargeButton)
        } catch (_: RemoteException) {
            MiPayHCEKitConstants.RESULT_ERR_REMOTE
        }
    }

    fun clearCardBalance(cardId: String): Int {
        if (cardId.isBlank()) {
            return MiPayHCEKitConstants.RESULT_ERR_INVALID_ARGUMENT
        }
        return try {
            remote.updateCardBalance(cardId, false, 0L, false)
        } catch (_: RemoteException) {
            MiPayHCEKitConstants.RESULT_ERR_REMOTE
        }
    }

    fun getScopedCards(): List<MiPayHCEKitCardInfo> {
        return try {
            remote.scopedCards
                ?.mapNotNull(MiPayHCEKitCardInfo::fromBundle)
                .orEmpty()
        } catch (_: RemoteException) {
            emptyList()
        } catch (_: Throwable) {
            // Backward compatibility when connected to an older host without getScopedCards().
            emptyList()
        }
    }
}
