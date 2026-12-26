package com.akinachan.mipayhce.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Stars
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.akinachan.mipayhce.R
import com.akinachan.mipayhce.data.model.HceServiceInfo
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.enhance.EnhancedHceServiceConfig
import com.akinachan.mipayhce.kit.KitModuleConfig
import com.akinachan.mipayhce.kit.KitModuleInfo
import com.akinachan.mipayhce.kit.KitScopeMode
import com.akinachan.mipayhce.ui.components.drawableToBitmap
import com.akinachan.mipayhce.ui.sheets.ModuleScopeBottomSheet

@Composable
fun ModulesTab(
    modifier: Modifier = Modifier,
    modules: List<KitModuleInfo>,
    moduleConfigs: Map<String, KitModuleConfig>,
    isScanning: Boolean,
    cards: List<InjectedHceCard>,
    enhancedServices: List<EnhancedHceServiceConfig>,
    scannedServices: List<HceServiceInfo>,
    onToggleEnabled: (KitModuleInfo, Boolean) -> Unit,
    onToggleServiceScope: (KitModuleInfo, String, Boolean) -> Unit,
    onSelectRecommendedScopes: (KitModuleInfo) -> Unit
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var scopeSheetModuleKey by rememberSaveable { mutableStateOf<String?>(null) }

    val filteredModules = remember(modules, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) {
            modules
        } else {
            modules.filter { module ->
                module.moduleName.lowercase().contains(q) ||
                    module.appName.lowercase().contains(q) ||
                    module.packageName.lowercase().contains(q) ||
                    module.serviceClassName.lowercase().contains(q) ||
                    module.description.lowercase().contains(q)
            }
        }
    }

    Column(modifier = modifier) {
        if (modules.isNotEmpty()) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text(stringResource(R.string.modules_search_placeholder)) },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Rounded.Clear, contentDescription = stringResource(R.string.action_clear))
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(28.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }

        if (isScanning && modules.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.modules_scanning),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            return
        }

        if (modules.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                ElevatedCard(
                    shape = RoundedCornerShape(28.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 36.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = CircleShape,
                            modifier = Modifier.size(64.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.Extension,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(32.dp)
                                )
                            }
                        }
                        Spacer(Modifier.height(20.dp))
                        Text(
                            text = stringResource(R.string.modules_empty_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.modules_empty_desc),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            return
        }

        if (filteredModules.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.scanner_empty_no_match, searchQuery),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            return
        }

        LazyColumn(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text(
                    text = stringResource(R.string.modules_found_count, modules.size),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                )
            }
            items(filteredModules, key = { it.uniqueKey }) { module ->
                val config = moduleConfigs[module.uniqueKey]
                KitModuleCard(
                    module = module,
                    enabled = config?.enabled == true && module.isCompatible,
                    selectedScopeCount = config?.selectedServiceKeys?.size ?: 0,
                    onToggleEnabled = { onToggleEnabled(module, it) },
                    onConfigureScope = { scopeSheetModuleKey = module.uniqueKey }
                )
            }
            item { Spacer(Modifier.height(12.dp)) }
        }
    }

    val activeSheetModule = scopeSheetModuleKey?.let { key ->
        modules.firstOrNull { it.uniqueKey == key }
    }
    if (activeSheetModule != null) {
        val activeConfig = moduleConfigs[activeSheetModule.uniqueKey]
        ModuleScopeBottomSheet(
            module = activeSheetModule,
            selectedServiceKeys = activeConfig?.selectedServiceKeys ?: emptySet(),
            cards = cards,
            enhancedServices = enhancedServices,
            scannedServices = scannedServices,
            onToggleService = { serviceKey, selected ->
                onToggleServiceScope(activeSheetModule, serviceKey, selected)
            },
            onSelectRecommended = {
                onSelectRecommendedScopes(activeSheetModule)
            },
            onDismiss = { scopeSheetModuleKey = null }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KitModuleCard(
    module: KitModuleInfo,
    enabled: Boolean,
    selectedScopeCount: Int,
    onToggleEnabled: (Boolean) -> Unit,
    onConfigureScope: () -> Unit
) {
    val context = LocalContext.current
    val appIcon: ImageBitmap? = remember(module.packageName) {
        try {
            drawableToBitmap(context.packageManager.getApplicationIcon(module.packageName))?.asImageBitmap()
        } catch (_: Throwable) {
            null
        }
    }

    OutlinedCard(
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (appIcon != null) {
                        Image(
                            bitmap = appIcon,
                            contentDescription = module.appName,
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                        )
                    } else {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.size(44.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.Extension,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = module.moduleName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (module.appName.isNotBlank() && module.appName != module.moduleName) {
                            Text(
                                text = module.appName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = enabled,
                        enabled = module.isCompatible,
                        onCheckedChange = onToggleEnabled
                    )
                }

                Spacer(Modifier.height(8.dp))
                Text(
                    text = module.uniqueKey,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                if (module.description.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = module.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(Modifier.height(10.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    KitVersionBadge(
                        version = module.apiVersion,
                        compatible = module.isCompatible
                    )
                    KitScopeModeBadge(scopeMode = module.scopeMode)
                }
            }

            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onConfigureScope)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.kit_scope_row_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = if (selectedScopeCount == 0) {
                            stringResource(R.string.kit_scope_selected_none)
                        } else {
                            stringResource(R.string.kit_scope_selected_count, selectedScopeCount)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (selectedScopeCount > 0) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun KitVersionBadge(
    version: Int?,
    compatible: Boolean
) {
    val containerColor = if (compatible) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.errorContainer
    }
    val contentColor = if (compatible) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.error
    }
    val icon = if (compatible) {
        Icons.Rounded.Extension
    } else {
        Icons.Rounded.ErrorOutline
    }
    val label = when {
        version == null -> stringResource(R.string.badge_kit_unavailable)
        compatible -> stringResource(R.string.badge_kit_version, version)
        else -> stringResource(R.string.badge_kit_incompatible, version)
    }

    Surface(
        color = containerColor,
        shape = RoundedCornerShape(6.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(12.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun KitScopeModeBadge(scopeMode: KitScopeMode) {
    val containerColor = when (scopeMode) {
        KitScopeMode.STATIC -> MaterialTheme.colorScheme.tertiaryContainer
        KitScopeMode.RECOMMENDED -> MaterialTheme.colorScheme.secondaryContainer
        KitScopeMode.UNRESTRICTED -> MaterialTheme.colorScheme.surfaceVariant
    }
    val contentColor = when (scopeMode) {
        KitScopeMode.STATIC -> MaterialTheme.colorScheme.onTertiaryContainer
        KitScopeMode.RECOMMENDED -> MaterialTheme.colorScheme.onSecondaryContainer
        KitScopeMode.UNRESTRICTED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val icon = when (scopeMode) {
        KitScopeMode.STATIC -> Icons.Rounded.Lock
        KitScopeMode.RECOMMENDED -> Icons.Rounded.Stars
        KitScopeMode.UNRESTRICTED -> Icons.Rounded.Public
    }
    val labelRes = when (scopeMode) {
        KitScopeMode.STATIC -> R.string.kit_scope_mode_static
        KitScopeMode.RECOMMENDED -> R.string.kit_scope_mode_recommended
        KitScopeMode.UNRESTRICTED -> R.string.kit_scope_mode_unrestricted
    }

    Surface(
        color = containerColor,
        shape = RoundedCornerShape(6.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(12.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.labelSmall,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
