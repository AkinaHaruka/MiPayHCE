package com.akinachan.mipayhce.data.bridge

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.enhance.EnhanceCard
import com.akinachan.mipayhce.enhance.EnhancedHceServiceConfig
import com.akinachan.mipayhce.kit.KitModuleConfig
import com.akinachan.mipayhce.xposed.adapter.SystemAdapterRegistry
import com.akinachan.mipayhce.xposed.core.port.SystemAdapter
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

data class XposedStatus(
    val connected: Boolean = false,
    val frameworkName: String = "",
    val frameworkVersion: String = "",
    val apiVersion: Int = 0,
    val remoteCapable: Boolean = false,
    val systemCapable: Boolean = false,
    val dynamicScopeSupported: Boolean = false,
    val adapterId: String? = null,
    val adapterDisplayName: String? = null,
    val requiredScopePackages: Set<String> = emptySet(),
    val grantedScopePackages: Set<String> = emptySet(),
    val missingScopePackages: Set<String> = emptySet(),
    val scopeRequestInProgress: Boolean = false,
    val lastScopeRequestError: String? = null
)

object XposedServiceBridge {
    private const val TAG = "MiPayHCE-Bridge"

    @Volatile
    private var xposedService: XposedService? = null

    @Volatile
    private var appContextRef: Context? = null

    @Volatile
    private var autoRequestedOnBind: Boolean = false

    private val _status = MutableStateFlow(XposedStatus())
    val status: StateFlow<XposedStatus> = _status.asStateFlow()

    internal fun currentService(): XposedService? = xposedService

    fun init(appContext: Context) {
        val ctx = appContext.applicationContext
        appContextRef = ctx
        refreshScopeStatus(ctx)

        try {
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    xposedService = service
                    val props = service.frameworkProperties
                    val remoteCapable = (props and XposedService.PROP_CAP_REMOTE) != 0L
                    val systemCapable = (props and XposedService.PROP_CAP_SYSTEM) != 0L
                    val dynamicScopeSupported = service.apiVersion >= 100
                    val snapshot = buildScopeSnapshot(ctx, service)
                    _status.value = XposedStatus(
                        connected = true,
                        frameworkName = service.frameworkName,
                        frameworkVersion = service.frameworkVersion,
                        apiVersion = service.apiVersion,
                        remoteCapable = remoteCapable,
                        systemCapable = systemCapable,
                        dynamicScopeSupported = dynamicScopeSupported,
                        adapterId = snapshot.adapterId,
                        adapterDisplayName = snapshot.adapterDisplayName,
                        requiredScopePackages = snapshot.requiredPackages,
                        grantedScopePackages = snapshot.grantedPackages,
                        missingScopePackages = snapshot.missingPackages,
                        scopeRequestInProgress = false,
                        lastScopeRequestError = null
                    )
                    Log.i(
                        TAG,
                        "Bound to ${service.frameworkName} ${service.frameworkVersion} " +
                            "(API ${service.apiVersion}, remote=$remoteCapable, system=$systemCapable, " +
                            "adapter=${snapshot.adapterId}, required=${snapshot.requiredPackages}, " +
                            "granted=${snapshot.grantedPackages}, missing=${snapshot.missingPackages})"
                    )
                    syncLocalToRemote(ctx)
                    if (dynamicScopeSupported && snapshot.missingPackages.isNotEmpty() && !autoRequestedOnBind) {
                        autoRequestedOnBind = true
                        requestRequiredScope(ctx)
                    }
                }

                override fun onServiceDied(service: XposedService) {
                    if (xposedService === service) {
                        xposedService = null
                    }
                    val snapshot = buildScopeSnapshot(ctx, null)
                    _status.value = XposedStatus(
                        connected = false,
                        adapterId = snapshot.adapterId,
                        adapterDisplayName = snapshot.adapterDisplayName,
                        requiredScopePackages = snapshot.requiredPackages
                    )
                    Log.w(TAG, "XposedService died")
                }
            })
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to register XposedService listener", t)
        }
    }

    fun refreshScopeStatus(
        context: Context? = appContextRef,
        clearInProgress: Boolean = false
    ): XposedStatus {
        val ctx = context?.applicationContext ?: appContextRef
        val service = xposedService
        val current = _status.value
        val snapshot = buildScopeSnapshot(ctx, service)
        val updated = if (service != null) {
            val props = try {
                service.frameworkProperties
            } catch (_: Throwable) {
                0L
            }
            val apiVersion = try {
                service.apiVersion
            } catch (_: Throwable) {
                current.apiVersion
            }
            current.copy(
                connected = true,
                remoteCapable = (props and XposedService.PROP_CAP_REMOTE) != 0L,
                systemCapable = (props and XposedService.PROP_CAP_SYSTEM) != 0L,
                dynamicScopeSupported = apiVersion >= 100,
                adapterId = snapshot.adapterId,
                adapterDisplayName = snapshot.adapterDisplayName,
                requiredScopePackages = snapshot.requiredPackages,
                grantedScopePackages = snapshot.grantedPackages,
                missingScopePackages = snapshot.missingPackages,
                scopeRequestInProgress = if (clearInProgress || snapshot.missingPackages.isEmpty()) {
                    false
                } else {
                    current.scopeRequestInProgress
                },
                lastScopeRequestError = if (snapshot.missingPackages.isEmpty()) null else current.lastScopeRequestError
            )
        } else {
            current.copy(
                connected = false,
                dynamicScopeSupported = false,
                adapterId = snapshot.adapterId,
                adapterDisplayName = snapshot.adapterDisplayName,
                requiredScopePackages = snapshot.requiredPackages,
                grantedScopePackages = emptySet(),
                missingScopePackages = emptySet(),
                scopeRequestInProgress = false
            )
        }
        _status.value = updated
        return updated
    }

    fun requestRequiredScope(
        context: Context,
        onResult: ((approved: Boolean, message: String?) -> Unit)? = null
    ) {
        val ctx = context.applicationContext
        appContextRef = ctx
        val current = refreshScopeStatus(ctx)
        val service = xposedService
        if (service == null || !current.connected) {
            onResult?.invoke(false, "Xposed service not connected")
            return
        }
        if (!current.dynamicScopeSupported) {
            val msg = "Dynamic scope is not supported by this framework"
            _status.value = current.copy(lastScopeRequestError = msg)
            onResult?.invoke(false, msg)
            return
        }
        val missing = current.missingScopePackages.toList()
        if (missing.isEmpty()) {
            _status.value = current.copy(scopeRequestInProgress = false, lastScopeRequestError = null)
            onResult?.invoke(true, null)
            return
        }

        _status.value = current.copy(scopeRequestInProgress = true, lastScopeRequestError = null)
        Log.i(TAG, "Requesting dynamic Xposed scope: $missing")

        try {
            service.requestScope(missing, object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: List<String>) {
                    Log.i(TAG, "Dynamic scope approved: $approved")
                    val refreshed = refreshScopeStatus(ctx)
                    _status.value = refreshed.copy(
                        scopeRequestInProgress = false,
                        lastScopeRequestError = null
                    )
                    onResult?.invoke(true, null)
                }

                override fun onScopeRequestFailed(message: String) {
                    Log.w(TAG, "Dynamic scope request failed: $message")
                    val refreshed = refreshScopeStatus(ctx)
                    val cleanMsg = message.trim().ifEmpty { null }
                    _status.value = refreshed.copy(
                        scopeRequestInProgress = false,
                        lastScopeRequestError = cleanMsg
                    )
                    onResult?.invoke(false, cleanMsg)
                }
            })
        } catch (t: Throwable) {
            val msg = t.message?.trim()?.ifEmpty { null } ?: t.javaClass.simpleName
            Log.e(TAG, "Failed to request dynamic Xposed scope: $missing", t)
            val refreshed = refreshScopeStatus(ctx)
            _status.value = refreshed.copy(
                scopeRequestInProgress = false,
                lastScopeRequestError = msg
            )
            onResult?.invoke(false, msg)
        }
    }

    private data class ScopeSnapshot(
        val adapterId: String?,
        val adapterDisplayName: String?,
        val requiredPackages: Set<String>,
        val grantedPackages: Set<String>,
        val missingPackages: Set<String>
    )

    private fun buildScopeSnapshot(context: Context?, service: XposedService?): ScopeSnapshot {
        val adapter = resolveActiveAdapterSafely()
        val required = resolveInstalledRequiredPackages(context, adapter)
        val granted = readGrantedScopeSafely(service)
        val missing = if (service != null) {
            LinkedHashSet<String>().apply {
                for (pkg in required) {
                    if (pkg !in granted) add(pkg)
                }
            }
        } else {
            emptySet()
        }
        return ScopeSnapshot(
            adapterId = adapter?.id,
            adapterDisplayName = adapter?.displayName,
            requiredPackages = required,
            grantedPackages = granted,
            missingPackages = missing
        )
    }

    private fun resolveActiveAdapterSafely(): SystemAdapter? {
        return try {
            SystemAdapterRegistry.resolve()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to resolve active SystemAdapter", t)
            null
        }
    }

    private fun resolveInstalledRequiredPackages(
        context: Context?,
        adapter: SystemAdapter?
    ): Set<String> {
        val allCandidates = try {
            if (adapter != null) {
                LinkedHashSet<String>().apply {
                    addAll(adapter.nfcPackages)
                    addAll(adapter.walletPackages)
                }
            } else {
                SystemAdapterRegistry.currentRequiredPackages()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to read required packages from SystemAdapterRegistry", t)
            emptySet()
        }
        if (allCandidates.isEmpty()) return emptySet()

        val pm = context?.packageManager ?: return allCandidates
        if (adapter == null) {
            return allCandidates.filterTo(LinkedHashSet()) { isPackageInstalled(pm, it) }
        }

        val installedNfc = adapter.nfcPackages.filterTo(LinkedHashSet()) { isPackageInstalled(pm, it) }
        val installedWallet = adapter.walletPackages.filterTo(LinkedHashSet()) { isPackageInstalled(pm, it) }

        if (adapter.nfcPackages.isNotEmpty() && installedNfc.isEmpty()) {
            Log.w(TAG, "No installed NFC package found among ${adapter.nfcPackages} for adapter ${adapter.id}")
        }
        if (adapter.walletPackages.isNotEmpty() && installedWallet.isEmpty()) {
            Log.w(TAG, "No installed wallet package found among ${adapter.walletPackages} for adapter ${adapter.id}")
        }

        return LinkedHashSet<String>().apply {
            addAll(installedNfc)
            addAll(installedWallet)
        }
    }

    private fun isPackageInstalled(pm: PackageManager, packageName: String): Boolean {
        return try {
            pm.getPackageInfo(packageName, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun readGrantedScopeSafely(service: XposedService?): Set<String> {
        if (service == null) return emptySet()
        return try {
            service.scope.filterTo(LinkedHashSet()) { it.isNotBlank() }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to query XposedService.getScope()", t)
            emptySet()
        }
    }

    fun loadLocalCards(context: Context): List<InjectedHceCard> {
        val prefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        val json = prefs.getString(SharedConstants.KEY_CARDS_JSON, null)
        return InjectedHceCard.listFromJson(json)
    }

    fun saveCards(context: Context, cards: List<InjectedHceCard>) {
        val json = InjectedHceCard.listToJson(cards)
        val localPrefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        localPrefs.edit().putString(SharedConstants.KEY_CARDS_JSON, json).apply()

        val service = xposedService ?: return
        try {
            val remotePrefs = service.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs.edit().putString(SharedConstants.KEY_CARDS_JSON, json).apply()
            Log.i(TAG, "Synced ${cards.size} card(s) to remote preferences")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write remote preferences", t)
        }
    }

    fun loadLocalEnhancedServices(context: Context): List<EnhancedHceServiceConfig> {
        val prefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        val json = prefs.getString(SharedConstants.KEY_ENHANCED_SERVICES_JSON, null)
        return EnhancedHceServiceConfig.listFromJson(json)
    }

    fun saveEnhancedServices(context: Context, services: List<EnhancedHceServiceConfig>) {
        val json = EnhancedHceServiceConfig.listToJson(services)
        val localPrefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        localPrefs.edit().putString(SharedConstants.KEY_ENHANCED_SERVICES_JSON, json).apply()

        val service = xposedService ?: return
        try {
            val remotePrefs = service.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs.edit().putString(SharedConstants.KEY_ENHANCED_SERVICES_JSON, json).apply()
            Log.i(TAG, "Synced ${services.size} enhanced service(s) to remote preferences")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write enhanced services to remote preferences", t)
        }
    }

    fun loadLocalEnhancedCardsCache(context: Context): Map<String, List<EnhanceCard>> {
        val prefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        val json = prefs.getString(SharedConstants.KEY_ENHANCED_CARDS_CACHE_JSON, null)
        return EnhanceCard.mapFromJson(json)
    }

    fun saveEnhancedCardsCache(context: Context, cardsByService: Map<String, List<EnhanceCard>>) {
        val json = EnhanceCard.mapToJson(cardsByService)
        val localPrefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        localPrefs.edit().putString(SharedConstants.KEY_ENHANCED_CARDS_CACHE_JSON, json).apply()

        val service = xposedService ?: return
        try {
            val remotePrefs = service.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs.edit().putString(SharedConstants.KEY_ENHANCED_CARDS_CACHE_JSON, json).apply()
            val totalCards = cardsByService.values.sumOf { it.size }
            Log.i(TAG, "Synced $totalCards cached enhanced card(s) to remote preferences")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write enhanced cards cache to remote preferences", t)
        }
    }

    fun loadRequireFpWhenLocked(context: Context): Boolean {
        val prefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        return prefs.getBoolean(SharedConstants.KEY_REQUIRE_FP_WHEN_LOCKED, true)
    }

    fun saveRequireFpWhenLocked(context: Context, enabled: Boolean) {
        val localPrefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        localPrefs.edit().putBoolean(SharedConstants.KEY_REQUIRE_FP_WHEN_LOCKED, enabled).apply()

        val service = xposedService ?: return
        try {
            val remotePrefs = service.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs.edit().putBoolean(SharedConstants.KEY_REQUIRE_FP_WHEN_LOCKED, enabled).apply()
            Log.i(TAG, "Synced requireFpWhenLocked=$enabled to remote preferences")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write requireFpWhenLocked to remote preferences", t)
        }
    }

    fun loadForcedFpServices(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        val raw = prefs.getString(SharedConstants.KEY_FORCED_FP_SERVICES, null)
        return parseStringSetJson(raw)
    }

    fun saveForcedFpServices(context: Context, serviceKeys: Set<String>) {
        val json = JSONArray(serviceKeys.toList()).toString()
        val localPrefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        localPrefs.edit().putString(SharedConstants.KEY_FORCED_FP_SERVICES, json).apply()

        val service = xposedService ?: return
        try {
            val remotePrefs = service.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs.edit().putString(SharedConstants.KEY_FORCED_FP_SERVICES, json).apply()
            Log.i(TAG, "Synced ${serviceKeys.size} forced-FP service(s) to remote preferences")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write forcedFpServices to remote preferences", t)
        }
    }

    fun loadLocalKitModules(context: Context): List<KitModuleConfig> {
        val prefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        val json = prefs.getString(SharedConstants.KEY_KIT_MODULES_JSON, null)
        return KitModuleConfig.listFromJson(json)
    }

    fun saveKitModules(context: Context, configs: List<KitModuleConfig>) {
        val json = KitModuleConfig.listToJson(configs)
        val localPrefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        localPrefs.edit().putString(SharedConstants.KEY_KIT_MODULES_JSON, json).apply()

        val service = xposedService ?: return
        try {
            val remotePrefs = service.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs.edit().putString(SharedConstants.KEY_KIT_MODULES_JSON, json).apply()
            Log.i(TAG, "Synced ${configs.size} kit module(s) to remote preferences")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write kit modules to remote preferences", t)
        }
    }

    private fun parseStringSetJson(json: String?): Set<String> {
        if (json.isNullOrBlank()) return emptySet()
        return try {
            val arr = JSONArray(json)
            buildSet {
                for (i in 0 until arr.length()) {
                    val value = arr.optString(i, "").trim()
                    if (value.isNotEmpty()) add(value)
                }
            }
        } catch (_: Throwable) {
            emptySet()
        }
    }

    private fun syncLocalToRemote(context: Context) {
        saveCards(context, loadLocalCards(context))
        saveEnhancedServices(context, loadLocalEnhancedServices(context))
        saveEnhancedCardsCache(context, loadLocalEnhancedCardsCache(context))
        saveRequireFpWhenLocked(context, loadRequireFpWhenLocked(context))
        saveForcedFpServices(context, loadForcedFpServices(context))
        saveKitModules(context, loadLocalKitModules(context))
        RemoteCoverStore.pushAllLocalCoversToRemote(context, xposedService)
    }
}
