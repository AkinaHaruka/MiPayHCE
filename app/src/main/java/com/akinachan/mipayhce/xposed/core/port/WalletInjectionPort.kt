package com.akinachan.mipayhce.xposed.core.port

import android.content.Context
import android.graphics.Bitmap

interface WalletInjectionPort {
    fun install(classLoader: ClassLoader, listener: WalletEventListener)

    fun onVirtualCardActivated(cardId: String, mode: ActivationMode) {}
    fun cleanupOrphanCards(
        context: Context,
        isDeleted: (cardId: String) -> Boolean,
        isDisabledOrDeleted: (cardId: String) -> Boolean
    ) {}
    fun updateCardBalanceUi(cardId: String, overlay: BalanceOverlayData?) {}
    fun syncBalanceOverlaysUi(overlays: Map<String, BalanceOverlayData>) {}
    fun showTransactionResultUi(result: TransactionResultData): Boolean = false
}

interface WalletEventListener {
    fun onWalletContextReady(context: Context)
    fun isVirtualCard(cardId: String?): Boolean
    fun hasVirtualCards(): Boolean
    fun getInjectedCards(context: Context?): List<VirtualCardDescriptor>
    fun findVirtualCard(context: Context?, cardId: String): VirtualCardDescriptor?
    fun getRealAids(cardId: String): List<String>
    fun shouldRequireAuth(context: Context?, cardId: String): Boolean?
    fun onCardActivated(context: Context?, cardId: String, mode: ActivationMode): Boolean
    fun onCardDeactivated(context: Context?, cardId: String?, mode: ActivationMode)
    fun onSystemStateSynced(context: Context, activeCardId: String?, alreadyActivatedInSync: Boolean = false)
    fun loadCardCover(context: Context, cardId: String): Bitmap?
    fun getBalanceOverlay(cardId: String): BalanceOverlayData?
    fun onRechargeButtonClicked(context: Context?, cardId: String)
}
