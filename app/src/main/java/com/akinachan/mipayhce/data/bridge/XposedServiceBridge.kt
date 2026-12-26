package com.akinachan.mipayhce.data.bridge

import android.content.Context
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.enhance.EnhanceCard
import com.akinachan.mipayhce.enhance.EnhancedHceServiceConfig
import com.akinachan.mipayhce.kit.KitModuleConfig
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
    val remoteCapable: Boolean = false
)

object XposedServiceBridge {
    private const val TAG = "MiPayHCE-Bridge"

    @Volatile
    private var xposedService: XposedService? = null

    private val _status = MutableStateFlow(XposedStatus())
    val status: StateFlow<XposedStatus> = _status.asStateFlow()

    internal fun currentService(): XposedService? = xposedService

    fun init(appContext: Context) {
        try {
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    xposedService = service
                    val remoteCapable = (service.frameworkProperties and XposedService.PROP_CAP_REMOTE) != 0L
                    _status.value = XposedStatus(
                        connected = true,
                        frameworkName = service.frameworkName,
                        frameworkVersion = service.frameworkVersion,
                        apiVersion = service.apiVersion,
                        remoteCapable = remoteCapable
                    )
                    Log.i(TAG, "Bound to ${service.frameworkName} ${service.frameworkVersion} (API ${service.apiVersion}, remote=$remoteCapable)")
                    syncLocalToRemote(appContext)
                }

                override fun onServiceDied(service: XposedService) {
                    if (xposedService === service) {
                        xposedService = null
                    }
                    _status.value = XposedStatus(connected = false)
                    Log.w(TAG, "XposedService died")
                }
            })
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to register XposedService listener", t)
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
