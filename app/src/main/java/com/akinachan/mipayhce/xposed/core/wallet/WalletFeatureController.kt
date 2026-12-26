package com.akinachan.mipayhce.xposed.core.wallet

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.enhance.ResolvedEnhancedCard
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.core.kit.wallet.WalletKitBridgeClient
import com.akinachan.mipayhce.xposed.core.kit.wallet.WalletKitOverlayStore
import com.akinachan.mipayhce.xposed.core.port.ActivationMode
import com.akinachan.mipayhce.xposed.core.port.BalanceOverlayData
import com.akinachan.mipayhce.xposed.core.port.CardCategory
import com.akinachan.mipayhce.xposed.core.port.SystemAdapter
import com.akinachan.mipayhce.xposed.core.port.VirtualCardDescriptor
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import com.akinachan.mipayhce.xposed.core.port.WalletInjectionPort
import com.akinachan.mipayhce.xposed.core.wallet.bridge.ActivationBroadcaster
import com.akinachan.mipayhce.xposed.core.wallet.media.CardCoverLoader
import com.akinachan.mipayhce.xposed.core.wallet.store.OrphanCardPolicy
import com.akinachan.mipayhce.xposed.core.wallet.store.WalletCardStore
import io.github.libxposed.api.XposedModule

class WalletFeatureController(
    private val module: XposedModule,
    private val adapter: SystemAdapter,
    private val walletPort: WalletInjectionPort
) : WalletEventListener {

    @Volatile
    private var appContext: Context? = null

    private val coverLoader = CardCoverLoader(module)
    private val activationBroadcaster = ActivationBroadcaster(module, adapter.nfcPackages)

    private lateinit var orphanCardPolicy: OrphanCardPolicy

    private val cardStore: WalletCardStore = WalletCardStore(
        module = module,
        onCoverCacheInvalidated = { coverLoader.evictAll() },
        onCardsChanged = { orphanCardPolicy.scheduleReconcile() }
    )

    private val overlayStore = WalletKitOverlayStore()
    private val kitBridgeClient = WalletKitBridgeClient(
        module = module,
        nfcPackages = adapter.nfcPackages,
        overlayStore = overlayStore
    )

    init {
        orphanCardPolicy = OrphanCardPolicy(
            module = module,
            cardStore = cardStore,
            walletPort = walletPort
        )
    }

    fun install(classLoader: ClassLoader) {
        cardStore.init()
        kitBridgeClient.onBalanceUpdated = { cardId, overlay ->
            walletPort.updateCardBalanceUi(cardId, overlay)
        }
        kitBridgeClient.onOverlaysSynced = { overlays ->
            walletPort.syncBalanceOverlaysUi(overlays)
        }
        kitBridgeClient.onTransactionResult = { result ->
            walletPort.showTransactionResultUi(result)
        }
        walletPort.install(classLoader, this)
    }

    override fun onWalletContextReady(context: Context) {
        val appCtx = context.applicationContext ?: context
        appContext = appCtx
        orphanCardPolicy.attachContext(appCtx, triggerReconcile = false)
        kitBridgeClient.ensureRegistered(appCtx)
    }

    override fun isVirtualCard(cardId: String?): Boolean = SharedConstants.isSyntheticAid(cardId)

    override fun hasVirtualCards(): Boolean {
        return cardStore.getEnabledCards().isNotEmpty() ||
            cardStore.getEnabledEnhancedServices().isNotEmpty()
    }

    override fun getInjectedCards(context: Context?): List<VirtualCardDescriptor> {
        val ctx = context ?: appContext
        if (ctx != null) {
            appContext = ctx.applicationContext ?: ctx
            kitBridgeClient.ensureRegistered(ctx)
        }
        cardStore.reloadCards()
        cardStore.reloadEnhancedServices()
        cardStore.refreshEnhancedCards(ctx)
        if (ctx != null) {
            orphanCardPolicy.attachContext(ctx, triggerReconcile = true)
        }

        val enabled = cardStore.getEnabledCards()
        val enhancedCards = cardStore.getCachedEnhancedCards()
        if (enabled.isEmpty() && enhancedCards.isEmpty()) {
            return emptyList()
        }

        val seen = HashSet<String>(enabled.size + enhancedCards.size)
        val result = ArrayList<VirtualCardDescriptor>(enabled.size + enhancedCards.size)

        for (card in enabled) {
            if (seen.add(card.syntheticAid)) {
                result.add(toDescriptor(ctx, card))
            }
        }
        for (resolved in enhancedCards) {
            if (seen.add(resolved.syntheticAid)) {
                result.add(toDescriptor(resolved))
            }
        }
        return result
    }

    override fun findVirtualCard(context: Context?, cardId: String): VirtualCardDescriptor? {
        if (!SharedConstants.isSyntheticAid(cardId)) return null
        val ctx = context ?: appContext

        cardStore.findCardByAid(cardId)?.let { return toDescriptor(ctx, it) }
        cardStore.findEnhancedCardByAid(cardId)?.let { return toDescriptor(it) }

        // Cold-start fallback when store hasn't been populated yet
        cardStore.reloadCards()
        cardStore.reloadEnhancedServices()
        cardStore.refreshEnhancedCards(ctx)

        cardStore.findCardByAid(cardId)?.let { return toDescriptor(ctx, it) }
        cardStore.findEnhancedCardByAid(cardId)?.let { return toDescriptor(it) }
        return null
    }

    override fun getRealAids(cardId: String): List<String> {
        if (!SharedConstants.isSyntheticAid(cardId)) return emptyList()
        return normalizeRealAids(cardStore.getRealAidsForSyntheticAid(cardId))
    }

    override fun shouldRequireAuth(context: Context?, cardId: String): Boolean? {
        if (!SharedConstants.isSyntheticAid(cardId)) return null
        val ctx = context ?: appContext
        cardStore.findCardByAid(cardId)?.let { card ->
            return cardStore.shouldRequireAuth(ctx, card)
        }
        cardStore.findEnhancedCardByAid(cardId)?.let { resolved ->
            return cardStore.shouldRequireAuthForEnhanced(resolved)
        }
        return null
    }

    override fun onCardActivated(context: Context?, cardId: String, mode: ActivationMode): Boolean {
        if (!SharedConstants.isSyntheticAid(cardId)) return false
        val ctx = context ?: appContext
        if (ctx != null) {
            appContext = ctx.applicationContext ?: ctx
            kitBridgeClient.ensureRegistered(ctx)
        }

        val persistent = mode == ActivationMode.PERSISTENT
        if (persistent) {
            cardStore.reloadCards()
            cardStore.reloadEnhancedServices()
            cardStore.refreshEnhancedCards(ctx)
        }

        var standardCard = cardStore.findCardByAid(cardId)
        var enhancedCard = if (standardCard == null) cardStore.findEnhancedCardByAid(cardId) else null
        if (!persistent && standardCard == null && enhancedCard == null) {
            cardStore.reloadCards()
            cardStore.reloadEnhancedServices()
            cardStore.refreshEnhancedCards(ctx)
            standardCard = cardStore.findCardByAid(cardId)
            enhancedCard = if (standardCard == null) cardStore.findEnhancedCardByAid(cardId) else null
        }

        if (standardCard != null) {
            activationBroadcaster.activateStandardCard(ctx, standardCard, persistent)
            walletPort.onVirtualCardActivated(standardCard.syntheticAid, mode)
            return true
        }
        if (enhancedCard != null) {
            activationBroadcaster.activateEnhancedCard(ctx, enhancedCard, persistent)
            walletPort.onVirtualCardActivated(enhancedCard.syntheticAid, mode)
            return true
        }
        return false
    }

    override fun onCardDeactivated(context: Context?, cardId: String?, mode: ActivationMode) {
        val ctx = context ?: appContext
        activationBroadcaster.deactivate(ctx, persistent = (mode == ActivationMode.PERSISTENT))
    }

    override fun onSystemStateSynced(
        context: Context,
        activeCardId: String?,
        alreadyActivatedInSync: Boolean
    ) {
        val appCtx = context.applicationContext ?: context
        appContext = appCtx
        kitBridgeClient.ensureRegistered(appCtx)
        orphanCardPolicy.attachContext(appCtx, triggerReconcile = true)

        if (SharedConstants.isSyntheticAid(activeCardId)) {
            if (!alreadyActivatedInSync) {
                module.log(
                    Log.INFO,
                    MiPayHceModule.TAG,
                    "System state sync re-activating default HCE card: $activeCardId"
                )
                onCardActivated(appCtx, activeCardId!!, ActivationMode.PERSISTENT)
            }
        } else {
            onCardDeactivated(appCtx, activeCardId, ActivationMode.PERSISTENT)
        }
    }

    override fun loadCardCover(context: Context, cardId: String): Bitmap? {
        if (!SharedConstants.isSyntheticAid(cardId)) return null
        var standardCard = cardStore.findCardByAid(cardId)
        var enhancedCard = if (standardCard == null) cardStore.findEnhancedCardByAid(cardId) else null
        if (standardCard == null && enhancedCard == null) {
            cardStore.reloadCards()
            cardStore.reloadEnhancedServices()
            cardStore.refreshEnhancedCards(context)
            standardCard = cardStore.findCardByAid(cardId)
            enhancedCard = if (standardCard == null) cardStore.findEnhancedCardByAid(cardId) else null
        }
        if (standardCard != null) {
            return coverLoader.loadStandardCover(standardCard)
        }
        if (enhancedCard != null) {
            return coverLoader.loadEnhancedCover(context, enhancedCard)
        }
        return null
    }

    override fun getBalanceOverlay(cardId: String): BalanceOverlayData? = overlayStore.get(cardId)

    override fun onRechargeButtonClicked(context: Context?, cardId: String) {
        kitBridgeClient.notifyChargeButtonPressed(context ?: appContext, cardId)
    }

    private fun toDescriptor(context: Context?, card: InjectedHceCard): VirtualCardDescriptor {
        return VirtualCardDescriptor(
            cardId = card.syntheticAid,
            displayName = card.cardName,
            category = CardCategory.ACCESS,
            realAids = normalizeRealAids(card.aids),
            requireAuth = cardStore.shouldRequireAuth(context, card),
            isEnhanced = false
        )
    }

    private fun toDescriptor(resolved: ResolvedEnhancedCard): VirtualCardDescriptor {
        return VirtualCardDescriptor(
            cardId = resolved.syntheticAid,
            displayName = resolved.card.displayName,
            category = CardCategory.ACCESS,
            realAids = normalizeRealAids(resolved.service.aids),
            requireAuth = cardStore.shouldRequireAuthForEnhanced(resolved),
            isEnhanced = true
        )
    }

    private fun normalizeRealAids(aids: List<String>): List<String> {
        return aids
            .map { it.trim().uppercase().trimEnd('*', '#') }
            .filter { it.isNotEmpty() }
            .distinct()
    }
}
