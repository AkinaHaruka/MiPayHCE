package com.akinachan.mipayhce.ui.viewmodel

import android.content.Context
import com.akinachan.mipayhce.data.bridge.XposedServiceBridge
import com.akinachan.mipayhce.kit.KitModuleConfig
import com.akinachan.mipayhce.kit.KitModuleInfo
import com.akinachan.mipayhce.kit.KitModuleScanner
import com.akinachan.mipayhce.kit.KitScopeMatcher
import com.akinachan.mipayhce.kit.KitScopeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class KitModuleController(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val onSnackbar: (String) -> Unit
) {
    private val _modules = MutableStateFlow<List<KitModuleInfo>>(emptyList())
    val modules: StateFlow<List<KitModuleInfo>> = _modules.asStateFlow()

    private val _moduleConfigs = MutableStateFlow<Map<String, KitModuleConfig>>(emptyMap())
    val moduleConfigs: StateFlow<Map<String, KitModuleConfig>> = _moduleConfigs.asStateFlow()

    private val _isScanningModules = MutableStateFlow(false)
    val isScanningModules: StateFlow<Boolean> = _isScanningModules.asStateFlow()

    @Volatile
    private var configsLoaded = false

    fun loadSaved() {
        scope.launch {
            ensureConfigsLoaded()
        }
    }

    fun scanModules() {
        if (_isScanningModules.value) return
        scope.launch {
            _isScanningModules.value = true
            ensureConfigsLoaded()
            val found = withContext(Dispatchers.IO) {
                KitModuleScanner.scanInstalledModules(appContext)
            }
            _modules.value = found
            reconcileConfigsWithInstalled(found)
            _isScanningModules.value = false
        }
    }

    fun toggleModuleEnabled(
        module: KitModuleInfo,
        enabled: Boolean,
        availableServiceKeys: Collection<String>
    ) {
        if (enabled && !module.isCompatible) return
        scope.launch {
            ensureConfigsLoaded()
            val existing = _moduleConfigs.value[module.uniqueKey]
            val existingKeys = existing?.let { sanitizeSelectedKeys(module, it.selectedServiceKeys) }
                ?: emptySet()
            val selectedKeys = if (
                enabled &&
                existingKeys.isEmpty() &&
                (module.scopeMode == KitScopeMode.STATIC || module.scopeMode == KitScopeMode.RECOMMENDED)
            ) {
                matchingAvailableKeys(module, availableServiceKeys)
            } else {
                existingKeys
            }
            val updatedConfig = KitModuleConfig(
                packageName = module.packageName,
                serviceClassName = module.serviceClassName,
                enabled = enabled,
                selectedServiceKeys = selectedKeys
            )
            persistConfig(module.uniqueKey, updatedConfig)
        }
    }

    fun toggleModuleServiceScope(
        module: KitModuleInfo,
        serviceKey: String,
        selected: Boolean
    ) {
        val normalizedKey = KitScopeMatcher.normalizeServiceKey(serviceKey)
            ?: serviceKey.trim().takeIf { it.isNotEmpty() }
            ?: return
        if (
            module.scopeMode == KitScopeMode.STATIC &&
            selected &&
            !KitScopeMatcher.matches(module.declaredScopes, normalizedKey)
        ) {
            return
        }
        scope.launch {
            ensureConfigsLoaded()
            val existing = _moduleConfigs.value[module.uniqueKey]
            val baseKeys = existing?.let { sanitizeSelectedKeys(module, it.selectedServiceKeys) }
                ?: emptySet()
            val updatedKeys = if (selected) {
                baseKeys + normalizedKey
            } else {
                baseKeys - normalizedKey - serviceKey
            }
            val updatedConfig = KitModuleConfig(
                packageName = module.packageName,
                serviceClassName = module.serviceClassName,
                enabled = existing?.enabled ?: false,
                selectedServiceKeys = sanitizeSelectedKeys(module, updatedKeys)
            )
            persistConfig(module.uniqueKey, updatedConfig)
        }
    }

    fun selectRecommendedScopes(
        module: KitModuleInfo,
        availableServiceKeys: Collection<String>
    ) {
        if (module.scopeMode == KitScopeMode.UNRESTRICTED) return
        scope.launch {
            ensureConfigsLoaded()
            val existing = _moduleConfigs.value[module.uniqueKey]
            val baseKeys = existing?.let { sanitizeSelectedKeys(module, it.selectedServiceKeys) }
                ?: emptySet()
            val matching = matchingAvailableKeys(module, availableServiceKeys)
            val updatedKeys = sanitizeSelectedKeys(module, baseKeys + matching)
            if (existing != null && updatedKeys == existing.selectedServiceKeys) {
                return@launch
            }
            val updatedConfig = KitModuleConfig(
                packageName = module.packageName,
                serviceClassName = module.serviceClassName,
                enabled = existing?.enabled ?: false,
                selectedServiceKeys = updatedKeys
            )
            persistConfig(module.uniqueKey, updatedConfig)
        }
    }

    private suspend fun ensureConfigsLoaded() {
        if (configsLoaded) return
        val loaded = withContext(Dispatchers.IO) {
            XposedServiceBridge.loadLocalKitModules(appContext)
        }
        if (!configsLoaded) {
            _moduleConfigs.value = loaded.associateBy { it.moduleKey }
            configsLoaded = true
        }
    }

    private suspend fun reconcileConfigsWithInstalled(found: List<KitModuleInfo>) {
        val foundByKey = found.associateBy { it.uniqueKey }
        val current = _moduleConfigs.value
        val reconciled = LinkedHashMap<String, KitModuleConfig>(current.size)
        var changed = false

        for ((key, config) in current) {
            val module = foundByKey[key]
            if (module == null) {
                changed = true
                continue
            }
            val sanitizedKeys = sanitizeSelectedKeys(module, config.selectedServiceKeys)
            val sanitizedEnabled = if (module.isCompatible) config.enabled else false
            val updated = if (
                sanitizedKeys != config.selectedServiceKeys ||
                sanitizedEnabled != config.enabled
            ) {
                changed = true
                config.copy(
                    enabled = sanitizedEnabled,
                    selectedServiceKeys = sanitizedKeys
                )
            } else {
                config
            }
            reconciled[key] = updated
        }

        if (changed) {
            _moduleConfigs.value = reconciled
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveKitModules(appContext, reconciled.values.toList())
            }
        }
    }

    private suspend fun persistConfig(moduleKey: String, config: KitModuleConfig) {
        val updatedMap = LinkedHashMap(_moduleConfigs.value)
        updatedMap[moduleKey] = config
        _moduleConfigs.value = updatedMap
        withContext(Dispatchers.IO) {
            XposedServiceBridge.saveKitModules(appContext, updatedMap.values.toList())
        }
    }

    private fun sanitizeSelectedKeys(
        module: KitModuleInfo,
        keys: Set<String>
    ): Set<String> {
        val normalized = keys.mapNotNull { raw ->
            KitScopeMatcher.normalizeServiceKey(raw) ?: raw.trim().takeIf { it.isNotEmpty() }
        }.toSet()
        return if (module.scopeMode == KitScopeMode.STATIC) {
            normalized.filter { KitScopeMatcher.matches(module.declaredScopes, it) }.toSet()
        } else {
            normalized
        }
    }

    private fun matchingAvailableKeys(
        module: KitModuleInfo,
        availableServiceKeys: Collection<String>
    ): Set<String> {
        return availableServiceKeys
            .mapNotNull { KitScopeMatcher.normalizeServiceKey(it) }
            .filter { KitScopeMatcher.matches(module.declaredScopes, it) }
            .toSet()
    }
}
