package com.akinachan.mipayhce.xposed.core.wallet.store

import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.enhance.EnhancedHceServiceConfig
import com.akinachan.mipayhce.enhance.ResolvedEnhancedCard
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import io.github.libxposed.api.XposedModule

internal class WalletCardStore(
    private val module: XposedModule,
    private val onCoverCacheInvalidated: () -> Unit,
    private val onCardsChanged: () -> Unit = {}
) {
    @Volatile
    private var cachedCards: List<InjectedHceCard> = emptyList()

    @Volatile
    private var requireAuthWhenLocked: Boolean = true

    @Volatile
    private var forcedAuthServices: Set<String> = emptySet()

    private var remotePrefs: SharedPreferences? = null

    private val enhancedRepo = WalletEnhancedCardRepository(
        module = module,
        remotePrefsProvider = { remotePrefs },
        onCoverCacheInvalidated = onCoverCacheInvalidated,
        onCardsChanged = onCardsChanged
    )

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            SharedConstants.KEY_CARDS_JSON -> {
                reloadCards()
                onCoverCacheInvalidated()
                onCardsChanged()
            }

            SharedConstants.KEY_ENHANCED_SERVICES_JSON -> {
                enhancedRepo.onServicesConfigChanged()
                onCoverCacheInvalidated()
                onCardsChanged()
            }

            SharedConstants.KEY_ENHANCED_CARDS_CACHE_JSON -> {
                enhancedRepo.onRemoteCacheSeedChanged()
                onCoverCacheInvalidated()
            }

            SharedConstants.KEY_REQUIRE_FP_WHEN_LOCKED,
            SharedConstants.KEY_FORCED_FP_SERVICES -> {
                reloadSettings()
            }
        }
    }

    fun init() {
        try {
            val prefs = module.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs = prefs
            prefs.registerOnSharedPreferenceChangeListener(prefsListener)
            reloadSettings()
            reloadCards()
            reloadEnhancedServices()
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to init remote preferences", t)
        }
    }

    fun reloadCards() {
        try {
            val json = remotePrefs?.getString(SharedConstants.KEY_CARDS_JSON, null)
            cachedCards = InjectedHceCard.listFromJson(json)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to reload cards", t)
        }
    }

    fun reloadEnhancedServices() = enhancedRepo.reloadServices()

    private fun reloadSettings() {
        try {
            val prefs = remotePrefs
            requireAuthWhenLocked = prefs?.getBoolean(SharedConstants.KEY_REQUIRE_FP_WHEN_LOCKED, true) ?: true
            val forcedRaw = prefs?.getString(SharedConstants.KEY_FORCED_FP_SERVICES, null)
            forcedAuthServices = ReflectUtils.parseStringSetJson(forcedRaw)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to reload settings", t)
        }
    }

    fun getAllCards(): List<InjectedHceCard> = cachedCards

    fun getEnabledCards(): List<InjectedHceCard> = cachedCards.filter { it.enabled }

    fun getAllEnhancedServices(): List<EnhancedHceServiceConfig> = enhancedRepo.getAllServices()

    fun getEnabledEnhancedServices(): List<EnhancedHceServiceConfig> = enhancedRepo.getEnabledServices()

    fun getCachedEnhancedCards(): List<ResolvedEnhancedCard> = enhancedRepo.getCachedCards()

    fun getConfirmedEnhancedServiceKeys(): Set<String> = enhancedRepo.getConfirmedServiceKeys()

    fun refreshEnhancedCards(context: Context?, force: Boolean = false) =
        enhancedRepo.refresh(context, force)

    fun findCardByAid(aid: String?): InjectedHceCard? {
        if (aid == null ||
            !aid.startsWith(SharedConstants.AID_PREFIX) ||
            aid.startsWith(SharedConstants.ENHANCED_AID_PREFIX)
        ) {
            return null
        }
        val id = aid.removePrefix(SharedConstants.AID_PREFIX)
        return cachedCards.firstOrNull { it.id == id }
    }

    fun findEnhancedCardByAid(aid: String?): ResolvedEnhancedCard? = enhancedRepo.findCardByAid(aid)

    fun getRealAidsForSyntheticAid(aid: String?): List<String> {
        if (!SharedConstants.isSyntheticAid(aid)) return emptyList()
        findCardByAid(aid)?.let { return it.aids }
        findEnhancedCardByAid(aid)?.let { return it.service.aids }
        return emptyList()
    }

    fun shouldRequireAuth(context: Context?, card: InjectedHceCard): Boolean {
        if (card.serviceKey in forcedAuthServices) return true
        if (!requireAuthWhenLocked || !card.requireDeviceUnlock) return false
        val km = context?.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return km.isKeyguardLocked && km.isKeyguardSecure
    }

    fun shouldRequireAuthForEnhanced(card: ResolvedEnhancedCard): Boolean {
        if (card.service.serviceKey in forcedAuthServices) return true
        return card.card.requiresBiometric
    }
}
