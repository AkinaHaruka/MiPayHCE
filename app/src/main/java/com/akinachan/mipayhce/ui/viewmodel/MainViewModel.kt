package com.akinachan.mipayhce.ui.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.akinachan.mipayhce.R
import com.akinachan.mipayhce.data.bridge.RemoteCoverStore
import com.akinachan.mipayhce.data.bridge.XposedServiceBridge
import com.akinachan.mipayhce.data.bridge.XposedStatus
import com.akinachan.mipayhce.data.model.HceServiceInfo
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.data.model.UidProfile
import com.akinachan.mipayhce.data.scanner.HceScanner
import com.akinachan.mipayhce.enhance.EnhanceCard
import com.akinachan.mipayhce.enhance.EnhancedHceServiceConfig
import com.akinachan.mipayhce.kit.KitModuleConfig
import com.akinachan.mipayhce.kit.KitModuleInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext

    val xposedStatus: StateFlow<XposedStatus> = XposedServiceBridge.status

    private val _services = MutableStateFlow<List<HceServiceInfo>>(emptyList())
    val services: StateFlow<List<HceServiceInfo>> = _services.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _cards = MutableStateFlow<List<InjectedHceCard>>(emptyList())
    val cards: StateFlow<List<InjectedHceCard>> = _cards.asStateFlow()

    private val _coverBitmaps = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val coverBitmaps: StateFlow<Map<String, Bitmap>> = _coverBitmaps.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _requireFpWhenLocked = MutableStateFlow(true)
    val requireFpWhenLocked: StateFlow<Boolean> = _requireFpWhenLocked.asStateFlow()

    private val _forcedFpServices = MutableStateFlow<Set<String>>(emptySet())
    val forcedFpServices: StateFlow<Set<String>> = _forcedFpServices.asStateFlow()

    private val editorController = CardEditorController(appContext, viewModelScope) {
        _snackbarMessage.value = it
    }
    private val enhancedController = EnhancedServiceController(appContext, viewModelScope) {
        _snackbarMessage.value = it
    }
    private val kitModuleController = KitModuleController(appContext, viewModelScope) {
        _snackbarMessage.value = it
    }

    val editorState: StateFlow<EditorState?> = editorController.editorState
    val enhancedServices: StateFlow<List<EnhancedHceServiceConfig>> = enhancedController.enhancedServices
    val enhancedCardsByService: StateFlow<Map<String, List<EnhanceCard>>> = enhancedController.enhancedCardsByService
    val enhancedCoverBitmaps: StateFlow<Map<String, Bitmap>> = enhancedController.enhancedCoverBitmaps
    val kitModules: StateFlow<List<KitModuleInfo>> = kitModuleController.modules
    val kitModuleConfigs: StateFlow<Map<String, KitModuleConfig>> = kitModuleController.moduleConfigs
    val isScanningKitModules: StateFlow<Boolean> = kitModuleController.isScanningModules

    init {
        _requireFpWhenLocked.value = XposedServiceBridge.loadRequireFpWhenLocked(appContext)
        _forcedFpServices.value = XposedServiceBridge.loadForcedFpServices(appContext)
        loadSavedCards()
        enhancedController.loadSaved()
        kitModuleController.loadSaved()
        scanServices()
    }

    fun setRequireFpWhenLocked(enabled: Boolean) {
        _requireFpWhenLocked.value = enabled
        viewModelScope.launch(Dispatchers.IO) {
            XposedServiceBridge.saveRequireFpWhenLocked(appContext, enabled)
        }
    }

    fun toggleForcedFpService(serviceKey: String, forced: Boolean) {
        val updated = if (forced) {
            _forcedFpServices.value + serviceKey
        } else {
            _forcedFpServices.value - serviceKey
        }
        _forcedFpServices.value = updated
        viewModelScope.launch(Dispatchers.IO) {
            XposedServiceBridge.saveForcedFpServices(appContext, updated)
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    fun refreshXposedScope() {
        viewModelScope.launch(Dispatchers.IO) {
            XposedServiceBridge.refreshScopeStatus(appContext, clearInProgress = true)
        }
    }

    fun requestRequiredScope() {
        viewModelScope.launch(Dispatchers.IO) {
            val status = XposedServiceBridge.refreshScopeStatus(appContext)
            if (!status.connected) {
                _snackbarMessage.value = appContext.getString(R.string.msg_scope_request_not_connected)
                return@launch
            }
            if (status.requiredScopePackages.isEmpty()) {
                _snackbarMessage.value = appContext.getString(R.string.msg_scope_no_adapter)
                return@launch
            }
            if (status.missingScopePackages.isEmpty()) {
                _snackbarMessage.value = appContext.getString(R.string.msg_scope_already_granted)
                return@launch
            }
            XposedServiceBridge.requestRequiredScope(appContext) { approved, message ->
                if (approved) {
                    val updated = XposedServiceBridge.status.value
                    _snackbarMessage.value = if (updated.missingScopePackages.isEmpty()) {
                        appContext.getString(R.string.msg_scope_request_approved)
                    } else {
                        appContext.getString(R.string.msg_scope_request_partial, updated.missingScopePackages.size)
                    }
                } else {
                    _snackbarMessage.value = if (message.isNullOrBlank()) {
                        appContext.getString(R.string.msg_scope_request_failed)
                    } else {
                        appContext.getString(R.string.msg_scope_request_failed_reason, message)
                    }
                }
            }
        }
    }

    fun scanServices() {
        refreshXposedScope()
        kitModuleController.scanModules()
        if (_isScanning.value) return
        viewModelScope.launch {
            _isScanning.value = true
            val found = withContext(Dispatchers.IO) {
                HceScanner.scanInstalledServices(appContext)
            }
            _services.value = found
            backfillUnlockFlags(found)
            enhancedController.backfillMetadata(found)
            _isScanning.value = false
        }
    }

    fun scanKitModules() = kitModuleController.scanModules()

    fun toggleKitModuleEnabled(module: KitModuleInfo, enabled: Boolean) {
        kitModuleController.toggleModuleEnabled(module, enabled, availableKitScopeServiceKeys())
    }

    fun toggleKitModuleServiceScope(module: KitModuleInfo, serviceKey: String, selected: Boolean) {
        kitModuleController.toggleModuleServiceScope(module, serviceKey, selected)
    }

    fun selectRecommendedKitScopes(module: KitModuleInfo) {
        kitModuleController.selectRecommendedScopes(module, availableKitScopeServiceKeys())
    }

    private fun availableKitScopeServiceKeys(): List<String> {
        val keys = LinkedHashSet<String>()
        _cards.value.forEach { keys.add(it.serviceKey) }
        enhancedServices.value.forEach { keys.add(it.serviceKey) }
        _services.value.forEach { keys.add(it.uniqueKey) }
        return keys.toList()
    }

    private suspend fun backfillUnlockFlags(found: List<HceServiceInfo>) {
        val currentCards = _cards.value
        if (currentCards.isEmpty()) return
        val byKey = found.associateBy { it.uniqueKey }
        var changed = false
        val updated = currentCards.map { card ->
            val info = byKey[card.serviceKey]
            if (info != null && card.requireDeviceUnlock != info.requireDeviceUnlock) {
                changed = true
                card.copy(requireDeviceUnlock = info.requireDeviceUnlock)
            } else {
                card
            }
        }
        if (changed) {
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveCards(appContext, updated)
            }
            _cards.value = updated
        }
    }

    fun addEnhancedService(service: HceServiceInfo) = enhancedController.add(service)

    fun toggleEnhancedServiceEnabled(serviceKey: String, enabled: Boolean) =
        enhancedController.toggleEnabled(serviceKey, enabled)

    fun removeEnhancedService(serviceKey: String) {
        val stillHasManual = _cards.value.any { it.serviceKey == serviceKey }
        enhancedController.remove(
            serviceKey = serviceKey,
            stillHasManualCard = stillHasManual,
            forcedFpServices = _forcedFpServices.value,
            onForcedFpUpdated = { _forcedFpServices.value = it }
        )
    }

    fun refreshEnhancedServiceCards(serviceKey: String? = null) =
        enhancedController.refresh(serviceKey)

    private fun loadSavedCards() {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                XposedServiceBridge.loadLocalCards(appContext)
            }
            _cards.value = loaded
            val bitmaps = withContext(Dispatchers.IO) {
                buildMap<String, Bitmap> {
                    for (card in loaded) {
                        val fileName = card.coverFileName ?: continue
                        RemoteCoverStore.loadLocalCoverBitmap(appContext, fileName)?.let { bmp ->
                            put(fileName, bmp)
                        }
                    }
                }
            }
            _coverBitmaps.value = bitmaps
        }
    }

    fun openAddEditor(service: HceServiceInfo) = editorController.openAdd(service)

    fun openEditEditor(card: InjectedHceCard) = editorController.openEdit(card)

    fun dismissEditor() = editorController.dismiss()

    fun updateEditorName(name: String) = editorController.updateName(name)

    fun updateEditorAccentColor(color: Int) = editorController.updateAccentColor(color)

    fun clearEditorCover() = editorController.clearCover()

    fun setEditorCoverFromUri(uri: Uri) = editorController.setCoverFromUri(uri)

    fun commitEditor() {
        editorController.commit(_cards.value, _coverBitmaps.value) { updatedCards, updatedBitmaps ->
            _coverBitmaps.value = updatedBitmaps
            _cards.value = updatedCards
        }
    }

    fun toggleCardEnabled(card: InjectedHceCard, enabled: Boolean) {
        viewModelScope.launch {
            val updated = _cards.value.map {
                if (it.id == card.id) it.copy(enabled = enabled) else it
            }
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveCards(appContext, updated)
            }
            _cards.value = updated
        }
    }

    fun selectCardUidProfile(cardId: String, profileId: String?) {
        viewModelScope.launch {
            val updated = _cards.value.map { card ->
                if (card.id == cardId) card.copy(activeUidProfileId = profileId) else card
            }
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveCards(appContext, updated)
            }
            _cards.value = updated
        }
    }

    fun saveUidProfile(
        cardId: String,
        profileId: String?,
        name: String,
        rawUidHex: String
    ): Boolean {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) {
            _snackbarMessage.value = appContext.getString(R.string.uid_name_empty)
            return false
        }
        val normalizedHex = UidProfile.normalizeHex(rawUidHex)
        if (!UidProfile.isValidHex(normalizedHex)) {
            _snackbarMessage.value = appContext.getString(R.string.uid_hex_invalid)
            return false
        }
        val updated = UidProfileManager.applySave(_cards.value, cardId, profileId, trimmedName, normalizedHex)
            ?: return false
        _cards.value = updated
        viewModelScope.launch(Dispatchers.IO) {
            XposedServiceBridge.saveCards(appContext, updated)
        }
        _snackbarMessage.value = appContext.getString(R.string.msg_uid_saved)
        return true
    }

    fun deleteUidProfile(cardId: String, profileId: String) {
        val updated = UidProfileManager.applyDelete(_cards.value, cardId, profileId) ?: return
        _cards.value = updated
        viewModelScope.launch(Dispatchers.IO) {
            XposedServiceBridge.saveCards(appContext, updated)
        }
        _snackbarMessage.value = appContext.getString(R.string.msg_uid_deleted)
    }

    fun deleteCard(card: InjectedHceCard) {
        viewModelScope.launch {
            val updated = _cards.value.filterNot { it.id == card.id }
            val stillHasService = updated.any { it.serviceKey == card.serviceKey } ||
                enhancedServices.value.any { it.serviceKey == card.serviceKey }
            val updatedForced = if (!stillHasService && card.serviceKey in _forcedFpServices.value) {
                _forcedFpServices.value - card.serviceKey
            } else {
                null
            }
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveCards(appContext, updated)
                RemoteCoverStore.deleteCoverImage(appContext, card.coverFileName)
                if (updatedForced != null) {
                    XposedServiceBridge.saveForcedFpServices(appContext, updatedForced)
                }
            }
            card.coverFileName?.let { name ->
                _coverBitmaps.value = _coverBitmaps.value - name
            }
            _cards.value = updated
            if (updatedForced != null) {
                _forcedFpServices.value = updatedForced
            }
            _snackbarMessage.value = appContext.getString(R.string.msg_card_removed, card.cardName)
        }
    }
}
