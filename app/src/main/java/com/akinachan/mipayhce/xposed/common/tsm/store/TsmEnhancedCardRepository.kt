package com.akinachan.mipayhce.xposed.common.tsm.store

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.enhance.EnhanceCard
import com.akinachan.mipayhce.enhance.EnhanceProtocol
import com.akinachan.mipayhce.enhance.EnhanceServiceClient
import com.akinachan.mipayhce.enhance.EnhancedHceServiceConfig
import com.akinachan.mipayhce.enhance.ResolvedEnhancedCard
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.tsm.render.TsmSlideViewRenderer
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Owns Extended HCE card caching inside com.miui.tsmclient:
 * - Two-tier persistent snapshot hydration (TSM local prefs + MiPayHCE app remote seed)
 * - Fast non-waking live probes when cached cards already exist
 * - Synchronous/asynchronous NFC-assisted wake-up and cover pre-caching when target apps are asleep
 */
internal class TsmEnhancedCardRepository(
    private val module: XposedModule,
    private val remotePrefsProvider: () -> SharedPreferences?,
    private val onCoverCacheInvalidated: () -> Unit,
    private val onCardsChanged: () -> Unit
) {
    private val cardsLock = Any()

    @Volatile
    private var cachedServices: List<EnhancedHceServiceConfig> = emptyList()

    @Volatile
    private var cachedCards: List<ResolvedEnhancedCard> = emptyList()

    private val confirmedServiceKeys: MutableSet<String> = HashSet()
    private val lastAsyncWakeMs = ConcurrentHashMap<String, Long>()

    @Volatile
    private var localSnapshotHydrated: Boolean = false

    @Volatile
    private var lastContext: Context? = null

    @Volatile
    private var lastRefreshMs: Long = 0L

    private val asyncWakeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MiPayHCE-EnhanceWakeRefresh").apply { isDaemon = true }
    }

    fun getAllServices(): List<EnhancedHceServiceConfig> = cachedServices

    fun getEnabledServices(): List<EnhancedHceServiceConfig> = cachedServices.filter { it.enabled }

    fun getCachedCards(): List<ResolvedEnhancedCard> = cachedCards

    fun getConfirmedServiceKeys(): Set<String> = synchronized(cardsLock) {
        HashSet(confirmedServiceKeys)
    }

    fun findCardByAid(aid: String?): ResolvedEnhancedCard? {
        if (aid == null || !aid.startsWith(SharedConstants.ENHANCED_AID_PREFIX)) return null
        return cachedCards.firstOrNull { it.syntheticAid == aid }
    }

    fun reloadServices() {
        try {
            val json = remotePrefsProvider()?.getString(SharedConstants.KEY_ENHANCED_SERVICES_JSON, null)
            val parsed = EnhancedHceServiceConfig.listFromJson(json)
            cachedServices = parsed
            val enabledByKey = parsed.filter { it.enabled }.associateBy { it.serviceKey }
            synchronized(cardsLock) {
                cachedCards = cachedCards.mapNotNull { resolved ->
                    val updatedSvc = enabledByKey[resolved.service.serviceKey] ?: return@mapNotNull null
                    resolved.copy(service = updatedSvc)
                }
                confirmedServiceKeys.retainAll(enabledByKey.keys)
            }
            hydratePersistedSnapshots(lastContext, forceReloadLocal = false)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to reload enhanced services", t)
        }
    }

    fun onServicesConfigChanged() {
        reloadServices()
        lastRefreshMs = 0L
    }

    fun onRemoteCacheSeedChanged() {
        hydratePersistedSnapshots(lastContext, forceReloadLocal = false, preferRemoteSeed = true)
        lastRefreshMs = 0L
    }

    fun refresh(context: Context?, force: Boolean = false) {
        if (context == null) return
        val appCtx = context.applicationContext ?: context
        lastContext = appCtx

        val enabledServices = getEnabledServices()
        if (enabledServices.isEmpty()) {
            synchronized(cardsLock) {
                cachedCards = emptyList()
                confirmedServiceKeys.clear()
            }
            lastRefreshMs = 0L
            return
        }

        hydratePersistedSnapshots(appCtx, forceReloadLocal = !localSnapshotHydrated)

        val now = System.currentTimeMillis()
        if (!force && now - lastRefreshMs < REFRESH_DEBOUNCE_MS) {
            return
        }
        lastRefreshMs = now

        val previousByService = synchronized(cardsLock) {
            cachedCards.groupBy { it.service.serviceKey }
        }
        val resolved = ArrayList<ResolvedEnhancedCard>()
        val servicesToWakeAsync = ArrayList<EnhancedHceServiceConfig>()
        val freshByService = HashMap<String, List<EnhanceCard>>()

        for (svc in enabledServices) {
            val cachedForSvc = previousByService[svc.serviceKey].orEmpty()
            if (cachedForSvc.isNotEmpty()) {
                val liveCards = queryServiceLive(
                    context = appCtx,
                    svc = svc,
                    allowWake = false,
                    versionTimeoutMs = FAST_LIVE_VERSION_TIMEOUT_MS,
                    cardsTimeoutMs = FAST_LIVE_CARDS_TIMEOUT_MS
                )
                if (liveCards != null) {
                    freshByService[svc.serviceKey] = liveCards
                    for (card in liveCards) {
                        resolved.add(ResolvedEnhancedCard(svc, card))
                    }
                } else {
                    resolved.addAll(cachedForSvc)
                    servicesToWakeAsync.add(svc)
                }
            } else {
                val liveCards = queryServiceLive(
                    context = appCtx,
                    svc = svc,
                    allowWake = true,
                    versionTimeoutMs = EnhanceServiceClient.CALL_TIMEOUT_MS,
                    cardsTimeoutMs = EnhanceServiceClient.CALL_TIMEOUT_MS
                )
                if (liveCards != null) {
                    freshByService[svc.serviceKey] = liveCards
                    for (card in liveCards) {
                        resolved.add(ResolvedEnhancedCard(svc, card))
                    }
                } else {
                    module.log(
                        Log.WARN,
                        MiPayHceModule.TAG,
                        "Enhanced service ${svc.serviceKey} unavailable even after NFC wake"
                    )
                }
            }
        }

        if (freshByService.isNotEmpty()) {
            saveLocalSnapshots(appCtx, freshByService)
        }

        val changed = synchronized(cardsLock) {
            for (serviceKey in freshByService.keys) {
                confirmedServiceKeys.add(serviceKey)
            }
            val prevSnapshot = cachedCards
            cachedCards = resolved
            prevSnapshot != resolved
        }
        if (changed) {
            onCardsChanged()
        }

        if (servicesToWakeAsync.isNotEmpty()) {
            scheduleAsyncWakeRefresh(appCtx, servicesToWakeAsync)
        }
    }

    private fun queryServiceLive(
        context: Context,
        svc: EnhancedHceServiceConfig,
        allowWake: Boolean,
        versionTimeoutMs: Long,
        cardsTimeoutMs: Long
    ): List<EnhanceCard>? {
        val version = EnhanceServiceClient.queryProtocolVersion(
            context = context,
            authority = svc.enhanceAuthority,
            serviceName = svc.serviceClassName,
            packageName = svc.packageName,
            allowWake = allowWake,
            timeoutMs = versionTimeoutMs
        )
        if (!EnhanceProtocol.isVersionCompatible(version)) {
            return null
        }
        return EnhanceServiceClient.queryCards(
            context = context,
            authority = svc.enhanceAuthority,
            serviceName = svc.serviceClassName,
            packageName = svc.packageName,
            allowWake = allowWake,
            timeoutMs = cardsTimeoutMs
        )
    }

    private fun scheduleAsyncWakeRefresh(
        context: Context,
        services: List<EnhancedHceServiceConfig>
    ) {
        val now = System.currentTimeMillis()
        val eligible = services.filter { svc ->
            val prev = lastAsyncWakeMs[svc.serviceKey] ?: 0L
            if (now - prev >= ASYNC_WAKE_COOLDOWN_MS) {
                lastAsyncWakeMs[svc.serviceKey] = now
                true
            } else {
                false
            }
        }
        if (eligible.isEmpty()) return

        asyncWakeExecutor.execute {
            for (svc in eligible) {
                try {
                    val liveCards = queryServiceLive(
                        context = context,
                        svc = svc,
                        allowWake = true,
                        versionTimeoutMs = EnhanceServiceClient.CALL_TIMEOUT_MS,
                        cardsTimeoutMs = EnhanceServiceClient.CALL_TIMEOUT_MS
                    ) ?: continue

                    for (card in liveCards) {
                        val uri = card.coverUri ?: continue
                        val bmp = EnhanceServiceClient.decodeCoverFromUri(context, uri)
                        if (bmp != null) {
                            TsmSlideViewRenderer.persistEnhancedCoverSync(context, svc.serviceKey, card.cardId, bmp)
                        }
                    }

                    saveLocalSnapshots(context, mapOf(svc.serviceKey to liveCards))

                    val enabledNow = getEnabledServices().firstOrNull { it.serviceKey == svc.serviceKey }
                        ?: continue

                    val updatedResolved = liveCards.map { ResolvedEnhancedCard(enabledNow, it) }
                    val changed = synchronized(cardsLock) {
                        confirmedServiceKeys.add(svc.serviceKey)
                        val prev = cachedCards
                        val keptOthers = prev.filterNot { it.service.serviceKey == svc.serviceKey }
                        val next = keptOthers + updatedResolved
                        cachedCards = next
                        prev != next
                    }

                    onCoverCacheInvalidated()
                    if (changed) {
                        onCardsChanged()
                    }
                    module.log(
                        Log.INFO,
                        MiPayHceModule.TAG,
                        "Async wake refreshed ${liveCards.size} card(s) for ${svc.serviceKey}"
                    )
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "Async wake refresh failed for ${svc.serviceKey}", t)
                }
            }
        }
    }

    /**
     * Populates missing/unconfirmed services from persisted snapshots (Tier 2: TSM local prefs,
     * Tier 1: remotePrefs seed synced by MiPayHCE main app). Never adds to confirmedServiceKeys
     * so orphan GC will not delete user rules for sleeping services.
     */
    private fun hydratePersistedSnapshots(
        context: Context?,
        forceReloadLocal: Boolean,
        preferRemoteSeed: Boolean = false
    ) {
        val enabledServices = getEnabledServices()
        if (enabledServices.isEmpty()) return

        val remoteSeed = try {
            EnhanceCard.mapFromJson(
                remotePrefsProvider()?.getString(SharedConstants.KEY_ENHANCED_CARDS_CACHE_JSON, null)
            )
        } catch (_: Throwable) {
            emptyMap()
        }

        val localSnapshot = if (context != null) {
            localSnapshotHydrated = true
            loadLocalSnapshots(context)
        } else {
            emptyMap()
        }

        synchronized(cardsLock) {
            val currentByService = cachedCards.groupBy { it.service.serviceKey }
            val merged = ArrayList<ResolvedEnhancedCard>()
            var hydratedAny = false

            for (svc in enabledServices) {
                val existing = currentByService[svc.serviceKey].orEmpty()
                val alreadyConfirmed = svc.serviceKey in confirmedServiceKeys
                if (!preferRemoteSeed && (alreadyConfirmed || (existing.isNotEmpty() && !forceReloadLocal))) {
                    merged.addAll(existing)
                    continue
                }
                val persisted = if (preferRemoteSeed) {
                    remoteSeed[svc.serviceKey] ?: localSnapshot[svc.serviceKey]
                } else {
                    localSnapshot[svc.serviceKey] ?: remoteSeed[svc.serviceKey]
                }
                if (!persisted.isNullOrEmpty()) {
                    for (card in persisted) {
                        merged.add(ResolvedEnhancedCard(svc, card))
                    }
                    hydratedAny = true
                } else {
                    merged.addAll(existing)
                }
            }

            if (hydratedAny || merged.size != cachedCards.size) {
                cachedCards = merged
            }
        }
    }

    private fun loadLocalSnapshots(context: Context): Map<String, List<EnhanceCard>> {
        return try {
            val prefs = context.getSharedPreferences(TSM_ENHANCED_CACHE_PREFS, Context.MODE_PRIVATE)
            EnhanceCard.mapFromJson(prefs.getString(KEY_TSM_LOCAL_CARDS_JSON, null))
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    private fun saveLocalSnapshots(context: Context, updates: Map<String, List<EnhanceCard>>) {
        if (updates.isEmpty()) return
        try {
            val prefs = context.getSharedPreferences(TSM_ENHANCED_CACHE_PREFS, Context.MODE_PRIVATE)
            val current = EnhanceCard.mapFromJson(prefs.getString(KEY_TSM_LOCAL_CARDS_JSON, null)).toMutableMap()
            val configuredKeys = cachedServices.map { it.serviceKey }.toSet()
            current.keys.retainAll(configuredKeys)
            current.putAll(updates)
            prefs.edit().putString(KEY_TSM_LOCAL_CARDS_JSON, EnhanceCard.mapToJson(current)).apply()
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to persist local enhanced card snapshot", t)
        }
    }

    companion object {
        private const val TSM_ENHANCED_CACHE_PREFS = "mipay_hce_enhanced_cache"
        private const val KEY_TSM_LOCAL_CARDS_JSON = "cards_by_service_json"
        private const val REFRESH_DEBOUNCE_MS = 1_500L
        private const val FAST_LIVE_VERSION_TIMEOUT_MS = 300L
        private const val FAST_LIVE_CARDS_TIMEOUT_MS = 500L
        private const val ASYNC_WAKE_COOLDOWN_MS = 10_000L
    }
}
