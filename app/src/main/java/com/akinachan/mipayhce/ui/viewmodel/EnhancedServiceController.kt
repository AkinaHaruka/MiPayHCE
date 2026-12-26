package com.akinachan.mipayhce.ui.viewmodel

import android.content.Context
import android.graphics.Bitmap
import com.akinachan.mipayhce.R
import com.akinachan.mipayhce.data.bridge.RemoteCoverStore
import com.akinachan.mipayhce.data.bridge.XposedServiceBridge
import com.akinachan.mipayhce.data.model.HceServiceInfo
import com.akinachan.mipayhce.enhance.EnhanceCard
import com.akinachan.mipayhce.enhance.EnhancedHceServiceConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class EnhancedServiceController(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val onSnackbar: (String) -> Unit
) {
    private val _enhancedServices = MutableStateFlow<List<EnhancedHceServiceConfig>>(emptyList())
    val enhancedServices: StateFlow<List<EnhancedHceServiceConfig>> = _enhancedServices.asStateFlow()

    private val _enhancedCardsByService = MutableStateFlow<Map<String, List<EnhanceCard>>>(emptyMap())
    val enhancedCardsByService: StateFlow<Map<String, List<EnhanceCard>>> = _enhancedCardsByService.asStateFlow()

    private val _enhancedCoverBitmaps = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val enhancedCoverBitmaps: StateFlow<Map<String, Bitmap>> = _enhancedCoverBitmaps.asStateFlow()

    fun loadSaved() {
        scope.launch {
            val (loaded, cachedCards, cachedCovers) = withContext(Dispatchers.IO) {
                val services = XposedServiceBridge.loadLocalEnhancedServices(appContext)
                val configuredKeys = services.map { it.serviceKey }.toSet()
                val cardsCache = XposedServiceBridge.loadLocalEnhancedCardsCache(appContext)
                    .filterKeys { it in configuredKeys }
                val covers = RemoteCoverStore.loadLocalEnhancedCoverBitmaps(appContext, cardsCache)
                Triple(services, cardsCache, covers)
            }
            _enhancedServices.value = loaded
            if (cachedCards.isNotEmpty()) {
                _enhancedCardsByService.value = cachedCards
            }
            if (cachedCovers.isNotEmpty()) {
                _enhancedCoverBitmaps.value = cachedCovers
            }
            if (loaded.isNotEmpty()) {
                refreshInternal(loaded)
            }
        }
    }

    suspend fun backfillMetadata(found: List<HceServiceInfo>) {
        val updated = EnhancedServiceManager.backfillMetadata(_enhancedServices.value, found) ?: return
        withContext(Dispatchers.IO) {
            XposedServiceBridge.saveEnhancedServices(appContext, updated)
        }
        _enhancedServices.value = updated
    }

    fun add(service: HceServiceInfo) {
        if (!service.isEnhanced || !service.isEnhanceCompatible) return
        val existing = _enhancedServices.value.firstOrNull { it.serviceKey == service.uniqueKey }
        if (existing != null) {
            onSnackbar(
                appContext.getString(
                    R.string.msg_enhanced_already_added,
                    service.serviceLabel.ifBlank { service.appName }
                )
            )
            return
        }
        val config = EnhancedServiceManager.createConfig(service)
        scope.launch {
            val updated = _enhancedServices.value + config
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveEnhancedServices(appContext, updated)
            }
            _enhancedServices.value = updated
            onSnackbar(
                appContext.getString(
                    R.string.msg_enhanced_added,
                    config.serviceLabel.ifBlank { config.appName }
                )
            )
            refreshInternal(listOf(config))
        }
    }

    fun toggleEnabled(serviceKey: String, enabled: Boolean) {
        scope.launch {
            val updated = _enhancedServices.value.map {
                if (it.serviceKey == serviceKey) it.copy(enabled = enabled) else it
            }
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveEnhancedServices(appContext, updated)
            }
            _enhancedServices.value = updated
        }
    }

    fun remove(
        serviceKey: String,
        stillHasManualCard: Boolean,
        forcedFpServices: Set<String>,
        onForcedFpUpdated: (Set<String>) -> Unit
    ) {
        scope.launch {
            val target = _enhancedServices.value.firstOrNull { it.serviceKey == serviceKey } ?: return@launch
            val updated = _enhancedServices.value.filterNot { it.serviceKey == serviceKey }
            val updatedForced = if (!stillHasManualCard && serviceKey in forcedFpServices) {
                forcedFpServices - serviceKey
            } else {
                null
            }
            val updatedCardsCache = _enhancedCardsByService.value - serviceKey
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveEnhancedServices(appContext, updated)
                XposedServiceBridge.saveEnhancedCardsCache(appContext, updatedCardsCache)
                RemoteCoverStore.syncEnhancedCovers(appContext, updatedCardsCache, _enhancedCoverBitmaps.value)
                if (updatedForced != null) {
                    XposedServiceBridge.saveForcedFpServices(appContext, updatedForced)
                }
            }
            _enhancedServices.value = updated
            _enhancedCardsByService.value = updatedCardsCache
            if (updatedForced != null) {
                onForcedFpUpdated(updatedForced)
            }
            onSnackbar(
                appContext.getString(
                    R.string.msg_enhanced_removed,
                    target.serviceLabel.ifBlank { target.appName }
                )
            )
        }
    }

    fun refresh(serviceKey: String? = null) {
        val targets = if (serviceKey != null) {
            _enhancedServices.value.filter { it.serviceKey == serviceKey }
        } else {
            _enhancedServices.value
        }
        if (targets.isEmpty()) return
        scope.launch {
            refreshInternal(targets)
            onSnackbar(appContext.getString(R.string.msg_enhanced_refreshed))
        }
    }

    private suspend fun refreshInternal(targets: List<EnhancedHceServiceConfig>) {
        val (fetchedCards, fetchedBitmaps) = withContext(Dispatchers.IO) {
            EnhancedServiceManager.fetchCardsAndCovers(appContext, targets)
        }
        val mergedBitmaps = if (fetchedBitmaps.isNotEmpty()) {
            (_enhancedCoverBitmaps.value + fetchedBitmaps).also {
                _enhancedCoverBitmaps.value = it
            }
        } else {
            _enhancedCoverBitmaps.value
        }
        if (fetchedCards.isNotEmpty()) {
            val configuredKeys = _enhancedServices.value.map { it.serviceKey }.toSet()
            val mergedCards = (_enhancedCardsByService.value + fetchedCards)
                .filterKeys { it in configuredKeys }
            _enhancedCardsByService.value = mergedCards
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveEnhancedCardsCache(appContext, mergedCards)
                RemoteCoverStore.syncEnhancedCovers(appContext, mergedCards, mergedBitmaps)
            }
        }
    }
}
