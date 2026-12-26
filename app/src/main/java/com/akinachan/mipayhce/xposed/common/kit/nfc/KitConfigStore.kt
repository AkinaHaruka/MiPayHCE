package com.akinachan.mipayhce.xposed.common.kit.nfc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Resources
import android.os.Bundle
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.enhance.EnhanceCard
import com.akinachan.mipayhce.enhance.EnhanceServiceClient
import com.akinachan.mipayhce.enhance.EnhancedHceServiceConfig
import com.akinachan.mipayhce.enhance.ResolvedEnhancedCard
import com.akinachan.mipayhce.kit.KitModuleConfig
import com.akinachan.mipayhce.kit.KitProtocol
import com.akinachan.mipayhce.kit.KitScopeMatcher
import com.akinachan.mipayhce.kit.MiPayHCEKitCardId
import com.akinachan.mipayhce.kit.MiPayHCEKitCardInfo
import com.akinachan.mipayhce.kit.MiPayHCEKitConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

internal data class ResolvedKitModule(
    val config: KitModuleConfig,
    val moduleKey: String,
    val packageName: String,
    val serviceClassName: String,
    val uid: Int,
    val effectiveServiceKeys: Set<String>,
    val allowedLaunchPackages: Set<String>
)

internal class KitConfigStore(
    private val module: XposedModule,
    private val onModulesUpdated: (List<ResolvedKitModule>) -> Unit
) {
    private val initialized = AtomicBoolean(false)
    private val reloadLock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var remotePrefs: SharedPreferences? = null

    @Volatile
    private var cardServiceKeyBySyntheticAid: Map<String, String> = emptyMap()

    @Volatile
    private var standardCards: List<InjectedHceCard> = emptyList()

    @Volatile
    private var enhancedServices: List<EnhancedHceServiceConfig> = emptyList()

    @Volatile
    private var enhancedCardsByService: Map<String, List<EnhanceCard>> = emptyMap()

    @Volatile
    private var resolvedModulesByKey: Map<String, ResolvedKitModule> = emptyMap()

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            SharedConstants.KEY_CARDS_JSON -> reloadCards()
            SharedConstants.KEY_ENHANCED_SERVICES_JSON -> reloadEnhancedServices()
            SharedConstants.KEY_ENHANCED_CARDS_CACHE_JSON -> reloadEnhancedCardsCache()
            SharedConstants.KEY_KIT_MODULES_JSON -> reloadModulesAndNotify()
            null -> {
                reloadCards()
                reloadEnhancedServices()
                reloadEnhancedCardsCache()
                reloadModulesAndNotify()
            }
        }
    }

    fun attachContext(context: Context) {
        appContext = context.applicationContext ?: context
        if (initialized.compareAndSet(false, true)) {
            initRemotePreferences()
        }
        reloadCards()
        reloadEnhancedServices()
        reloadEnhancedCardsCache()
        reloadModulesAndNotify()
    }

    fun resolveServiceKey(cardId: String): String? {
        if (cardId.isBlank()) return null
        if (MiPayHCEKitCardId.isExtendedCard(cardId)) {
            val rawServiceKey = MiPayHCEKitCardId.extractExtendedServiceKey(cardId) ?: return null
            return KitScopeMatcher.normalizeServiceKey(rawServiceKey) ?: rawServiceKey
        }
        if (MiPayHCEKitCardId.isStandardCard(cardId)) {
            return cardServiceKeyBySyntheticAid[cardId]
        }
        return null
    }

    fun getResolvedModule(moduleKey: String): ResolvedKitModule? = resolvedModulesByKey[moduleKey]

    fun getAllResolvedModules(): List<ResolvedKitModule> = resolvedModulesByKey.values.toList()

    fun getScopedCardsForModule(resolvedModule: ResolvedKitModule): List<MiPayHCEKitCardInfo> {
        val allowedServices = resolvedModule.effectiveServiceKeys
        if (allowedServices.isEmpty()) return emptyList()

        val seen = LinkedHashSet<String>()
        val result = ArrayList<MiPayHCEKitCardInfo>()

        for (card in standardCards) {
            val normalizedKey = KitScopeMatcher.normalizeServiceKey(card.serviceKey) ?: card.serviceKey
            if (normalizedKey !in allowedServices) continue
            if (seen.add(card.syntheticAid)) {
                result.add(
                    MiPayHCEKitCardInfo(
                        cardId = card.syntheticAid,
                        cardName = card.cardName,
                        packageName = card.packageName,
                        serviceClassName = card.serviceClassName,
                        isExtended = false,
                        rawCardId = card.id,
                        enabled = card.enabled
                    )
                )
            }
        }

        val ctx = appContext
        val cacheSnapshot = enhancedCardsByService
        for (svc in enhancedServices) {
            val normalizedKey = KitScopeMatcher.normalizeServiceKey(svc.serviceKey) ?: svc.serviceKey
            if (normalizedKey !in allowedServices) continue

            var enhCards = cacheSnapshot[svc.serviceKey]
                ?: cacheSnapshot.entries.firstOrNull { (k, _) ->
                    (KitScopeMatcher.normalizeServiceKey(k) ?: k) == normalizedKey
                }?.value
                .orEmpty()

            if (enhCards.isEmpty() && svc.enabled && ctx != null) {
                enhCards = try {
                    EnhanceServiceClient.queryCards(
                        context = ctx,
                        authority = svc.enhanceAuthority,
                        serviceName = svc.serviceClassName,
                        packageName = svc.packageName,
                        allowWake = false,
                        timeoutMs = 400L
                    ).orEmpty()
                } catch (_: Throwable) {
                    emptyList()
                }
            }

            for (enhCard in enhCards) {
                val resolved = ResolvedEnhancedCard(svc, enhCard)
                if (seen.add(resolved.syntheticAid)) {
                    result.add(
                        MiPayHCEKitCardInfo(
                            cardId = resolved.syntheticAid,
                            cardName = enhCard.displayName,
                            packageName = svc.packageName,
                            serviceClassName = svc.serviceClassName,
                            isExtended = true,
                            rawCardId = enhCard.cardId,
                            enabled = svc.enabled
                        )
                    )
                }
            }
        }

        return result
    }

    private fun initRemotePreferences() {
        try {
            val prefs = module.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs = prefs
            prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "KitConfigStore: failed to init remote preferences", t)
        }
    }

    private fun reloadCards() {
        try {
            val json = remotePrefs?.getString(SharedConstants.KEY_CARDS_JSON, null)
            val cards = InjectedHceCard.listFromJson(json)
            standardCards = cards
            val map = HashMap<String, String>(cards.size)
            for (card in cards) {
                val normalized = KitScopeMatcher.normalizeServiceKey(card.serviceKey) ?: card.serviceKey
                map[card.syntheticAid] = normalized
            }
            cardServiceKeyBySyntheticAid = map
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "KitConfigStore: failed to reload cards", t)
        }
    }

    private fun reloadEnhancedServices() {
        try {
            val json = remotePrefs?.getString(SharedConstants.KEY_ENHANCED_SERVICES_JSON, null)
            enhancedServices = EnhancedHceServiceConfig.listFromJson(json)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "KitConfigStore: failed to reload enhanced services", t)
        }
    }

    private fun reloadEnhancedCardsCache() {
        try {
            val json = remotePrefs?.getString(SharedConstants.KEY_ENHANCED_CARDS_CACHE_JSON, null)
            enhancedCardsByService = EnhanceCard.mapFromJson(json)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "KitConfigStore: failed to reload enhanced cards cache", t)
        }
    }

    private fun reloadModulesAndNotify() {
        val resolvedList = synchronized(reloadLock) {
            val ctx = appContext ?: return
            val json = try {
                remotePrefs?.getString(SharedConstants.KEY_KIT_MODULES_JSON, null)
            } catch (t: Throwable) {
                module.log(Log.ERROR, MiPayHceModule.TAG, "KitConfigStore: failed to read kit modules json", t)
                null
            }
            val configs = KitModuleConfig.listFromJson(json)
            val nextMap = LinkedHashMap<String, ResolvedKitModule>()
            for (config in configs) {
                if (!config.enabled) continue
                val resolved = verifyAndResolveModule(ctx, config) ?: continue
                nextMap[resolved.moduleKey] = resolved
            }
            resolvedModulesByKey = nextMap
            nextMap.values.toList()
        }
        try {
            onModulesUpdated(resolvedList)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "KitConfigStore: onModulesUpdated failed", t)
        }
    }

    private fun verifyAndResolveModule(context: Context, config: KitModuleConfig): ResolvedKitModule? {
        return try {
            val pm = context.packageManager
            val component = ComponentName.createRelative(config.packageName, config.serviceClassName)
            val queryIntent = Intent(MiPayHCEKitConstants.ACTION_MODULE_SERVICE).apply {
                setPackage(component.packageName)
            }
            val flags = PackageManager.GET_META_DATA or PackageManager.MATCH_ALL
            val matches = pm.queryIntentServices(queryIntent, flags)
            val serviceInfo = matches.firstOrNull { ri ->
                val si = ri.serviceInfo ?: return@firstOrNull false
                si.packageName == component.packageName && si.name == component.className
            }?.serviceInfo

            if (serviceInfo == null) {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "KitConfigStore: service not found or missing ${MiPayHCEKitConstants.ACTION_MODULE_SERVICE} for ${config.moduleKey}"
                )
                return null
            }

            val version = readVersionMetaData(serviceInfo.metaData)
            if (!KitProtocol.isVersionCompatible(version)) {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "KitConfigStore: incompatible kit version=$version for ${config.moduleKey} (supported ${KitProtocol.supportedVersionRangeLabel()})"
                )
                return null
            }

            val appInfo = serviceInfo.applicationInfo
            val uid = appInfo.uid
            val normalizedSelected = config.selectedServiceKeys
                .mapNotNull { KitScopeMatcher.normalizeServiceKey(it) }
                .toCollection(LinkedHashSet())

            val staticScopes = readStaticScope(pm, serviceInfo)
            val effectiveServiceKeys: Set<String> = if (staticScopes != null) {
                normalizedSelected.filterTo(LinkedHashSet()) { serviceKey ->
                    KitScopeMatcher.matches(staticScopes, serviceKey)
                }
            } else {
                normalizedSelected
            }

            val allowedLaunchPackages = LinkedHashSet<String>().apply {
                add(component.packageName)
                addAll(KitScopeMatcher.extractAllowedPackages(effectiveServiceKeys))
            }

            ResolvedKitModule(
                config = config,
                moduleKey = config.moduleKey,
                packageName = component.packageName,
                serviceClassName = component.className,
                uid = uid,
                effectiveServiceKeys = effectiveServiceKeys,
                allowedLaunchPackages = allowedLaunchPackages
            )
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "KitConfigStore: failed to verify ${config.moduleKey}", t)
            null
        }
    }

    private fun readVersionMetaData(metaData: Bundle?): Int? {
        if (metaData == null || !metaData.containsKey(MiPayHCEKitConstants.META_DATA_VERSION)) {
            return null
        }
        @Suppress("DEPRECATION")
        return when (val raw = metaData.get(MiPayHCEKitConstants.META_DATA_VERSION)) {
            is Int -> raw
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
    }

    private fun readStaticScope(pm: PackageManager, serviceInfo: ServiceInfo): List<String>? {
        val metaData = serviceInfo.metaData ?: return null
        if (!metaData.containsKey(MiPayHCEKitConstants.META_DATA_STATIC_SCOPE)) {
            return null
        }
        val resId = metaData.getInt(MiPayHCEKitConstants.META_DATA_STATIC_SCOPE, 0)
        if (resId != 0) {
            return try {
                val resources = pm.getResourcesForApplication(serviceInfo.applicationInfo)
                try {
                    KitScopeMatcher.parseEntries(resources.getStringArray(resId))
                } catch (_: Resources.NotFoundException) {
                    KitScopeMatcher.parseRawEntries(resources.getString(resId))
                }
            } catch (t: Throwable) {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "KitConfigStore: failed to read static_scope resource for ${serviceInfo.packageName}/${serviceInfo.name}",
                    t
                )
                emptyList()
            }
        }
        val raw = metaData.getString(MiPayHCEKitConstants.META_DATA_STATIC_SCOPE)
        return KitScopeMatcher.parseRawEntries(raw)
    }
}
