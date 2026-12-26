package com.akinachan.mipayhce.ui.sheets

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Stars
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.akinachan.mipayhce.kit.KitModuleInfo
import com.akinachan.mipayhce.kit.KitScopeMatcher
import com.akinachan.mipayhce.kit.KitScopeMode
import com.akinachan.mipayhce.ui.components.drawableToBitmap

private data class CandidateHceServiceItem(
    val serviceKey: String,
    val packageName: String,
    val displayNames: String,
    val aids: List<String>,
    val isAddedToMiPay: Boolean,
    val isDeclaredMatch: Boolean
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ModuleScopeBottomSheet(
    module: KitModuleInfo,
    selectedServiceKeys: Set<String>,
    cards: List<InjectedHceCard>,
    enhancedServices: List<EnhancedHceServiceConfig>,
    scannedServices: List<HceServiceInfo>,
    onToggleService: (String, Boolean) -> Unit,
    onSelectRecommended: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by remember { mutableStateOf("") }
    val context = LocalContext.current

    val normalizedSelectedKeys = remember(selectedServiceKeys) {
        selectedServiceKeys.map { KitScopeMatcher.normalizeServiceKey(it) ?: it }.toSet()
    }

    val candidates = remember(module, cards, enhancedServices, scannedServices) {
        val byKey = LinkedHashMap<String, CandidateHceServiceItem>()
        for ((rawKey, group) in cards.groupBy { it.serviceKey }) {
            val key = KitScopeMatcher.normalizeServiceKey(rawKey) ?: rawKey
            val existing = byKey[key]
            val names = group.map { it.cardName }.distinct()
            val aids = group.flatMap { it.aids }.distinct()
            if (existing == null) {
                byKey[key] = CandidateHceServiceItem(
                    serviceKey = key,
                    packageName = group.first().packageName,
                    displayNames = names.joinToString(" / "),
                    aids = aids,
                    isAddedToMiPay = true,
                    isDeclaredMatch = KitScopeMatcher.matches(module.declaredScopes, key)
                )
            } else {
                val mergedNames = (existing.displayNames.split(" / ") + names).distinct().joinToString(" / ")
                byKey[key] = existing.copy(
                    displayNames = mergedNames,
                    aids = (existing.aids + aids).distinct()
                )
            }
        }
        for (svc in enhancedServices) {
            val key = KitScopeMatcher.normalizeServiceKey(svc.serviceKey) ?: svc.serviceKey
            if (key !in byKey) {
                byKey[key] = CandidateHceServiceItem(
                    serviceKey = key,
                    packageName = svc.packageName,
                    displayNames = svc.serviceLabel.ifBlank { svc.appName },
                    aids = svc.aids,
                    isAddedToMiPay = true,
                    isDeclaredMatch = KitScopeMatcher.matches(module.declaredScopes, key)
                )
            }
        }
        if (module.scopeMode == KitScopeMode.STATIC || module.scopeMode == KitScopeMode.RECOMMENDED) {
            for (svc in scannedServices) {
                val key = KitScopeMatcher.normalizeServiceKey(svc.uniqueKey) ?: svc.uniqueKey
                if (key !in byKey && KitScopeMatcher.matches(module.declaredScopes, key)) {
                    byKey[key] = CandidateHceServiceItem(
                        serviceKey = key,
                        packageName = svc.packageName,
                        displayNames = svc.serviceLabel.ifBlank { svc.appName },
                        aids = svc.aids,
                        isAddedToMiPay = false,
                        isDeclaredMatch = true
                    )
                }
            }
        }

        val list = when (module.scopeMode) {
            KitScopeMode.STATIC -> byKey.values.filter { it.isDeclaredMatch }
            KitScopeMode.RECOMMENDED -> byKey.values.sortedWith(
                compareBy<CandidateHceServiceItem>(
                    { !it.isDeclaredMatch },
                    { !it.isAddedToMiPay },
                    { it.displayNames.lowercase() }
                )
            )
            KitScopeMode.UNRESTRICTED -> byKey.values.toList()
        }
        list
    }

    val uninstalledDeclaredScopes = remember(module, candidates, scannedServices) {
        if (module.scopeMode != KitScopeMode.STATIC) {
            emptyList()
        } else {
            module.declaredScopes.filter { entry ->
                val scopeList = listOf(entry)
                val matchedScanned = scannedServices.any {
                    KitScopeMatcher.matches(scopeList, it.uniqueKey)
                }
                val matchedCandidate = candidates.any {
                    KitScopeMatcher.matches(scopeList, it.serviceKey)
                }
                !matchedScanned && !matchedCandidate
            }
        }
    }

    val recommendedCandidates = remember(module, candidates) {
        if (module.scopeMode == KitScopeMode.RECOMMENDED) {
            candidates.filter { it.isDeclaredMatch }
        } else {
            emptyList()
        }
    }
    val allRecommendedSelected = remember(recommendedCandidates, normalizedSelectedKeys) {
        recommendedCandidates.isNotEmpty() &&
            recommendedCandidates.all { it.serviceKey in normalizedSelectedKeys }
    }

    val filteredCandidates = remember(candidates, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) {
            candidates
        } else {
            candidates.filter { item ->
                item.displayNames.lowercase().contains(q) ||
                    item.serviceKey.lowercase().contains(q) ||
                    item.aids.any { it.lowercase().contains(q) }
            }
        }
    }

    val filteredUninstalled = remember(uninstalledDeclaredScopes, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) {
            uninstalledDeclaredScopes
        } else {
            uninstalledDeclaredScopes.filter { it.lowercase().contains(q) }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
        ) {
            Text(
                text = stringResource(R.string.kit_scope_sheet_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = module.moduleName,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(12.dp))

            ScopeInfoBanner(scopeMode = module.scopeMode)

            if (module.scopeMode == KitScopeMode.RECOMMENDED && recommendedCandidates.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                AssistChip(
                    onClick = onSelectRecommended,
                    enabled = !allRecommendedSelected,
                    label = { Text(stringResource(R.string.kit_scope_select_recommended)) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.DoneAll,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                )
            }

            if (candidates.isNotEmpty() || uninstalledDeclaredScopes.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(R.string.search_placeholder)) },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Rounded.Clear, contentDescription = stringResource(R.string.action_clear))
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(Modifier.height(12.dp))

            if (filteredCandidates.isEmpty() && filteredUninstalled.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = when {
                            query.isNotBlank() -> stringResource(R.string.scanner_empty_no_match, query)
                            module.scopeMode == KitScopeMode.STATIC -> stringResource(R.string.kit_scope_empty_static)
                            else -> stringResource(R.string.kit_scope_empty_none)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(filteredCandidates, key = { it.serviceKey }) { item ->
                        val isSelected = item.serviceKey in normalizedSelectedKeys
                        val iconBitmap: ImageBitmap? = remember(item.packageName) {
                            try {
                                drawableToBitmap(context.packageManager.getApplicationIcon(item.packageName))?.asImageBitmap()
                            } catch (_: Throwable) {
                                null
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { onToggleService(item.serviceKey, !isSelected) }
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (iconBitmap != null) {
                                Image(
                                    bitmap = iconBitmap,
                                    contentDescription = item.displayNames,
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                )
                            } else {
                                Surface(
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            Icons.Rounded.Nfc,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.displayNames,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = item.serviceKey,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val showRecommendedBadge =
                                    module.scopeMode == KitScopeMode.RECOMMENDED && item.isDeclaredMatch
                                val showNotInMiPayBadge = !item.isAddedToMiPay
                                if (showRecommendedBadge || showNotInMiPayBadge) {
                                    Spacer(Modifier.height(4.dp))
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        if (showRecommendedBadge) {
                                            Surface(
                                                color = MaterialTheme.colorScheme.primaryContainer,
                                                shape = RoundedCornerShape(6.dp)
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.kit_scope_badge_recommended),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                        if (showNotInMiPayBadge) {
                                            Surface(
                                                color = MaterialTheme.colorScheme.surfaceVariant,
                                                shape = RoundedCornerShape(6.dp)
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.kit_scope_badge_not_in_mipay),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = isSelected,
                                onCheckedChange = { onToggleService(item.serviceKey, it) }
                            )
                        }
                    }

                    if (filteredUninstalled.isNotEmpty()) {
                        item(key = "header_uninstalled") {
                            Text(
                                text = stringResource(R.string.kit_scope_not_installed_section),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
                            )
                        }
                        items(filteredUninstalled, key = { "uninstalled_$it" }) { entry ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Info,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        text = entry,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                        shape = RoundedCornerShape(6.dp)
                                    ) {
                                        Text(
                                            text = stringResource(R.string.kit_scope_badge_not_installed),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScopeInfoBanner(scopeMode: KitScopeMode) {
    val (containerColor, contentColor, icon, textRes) = when (scopeMode) {
        KitScopeMode.STATIC -> BannerStyle(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
            icon = Icons.Rounded.Lock,
            textRes = R.string.kit_scope_static_banner
        )
        KitScopeMode.RECOMMENDED -> BannerStyle(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            icon = Icons.Rounded.Stars,
            textRes = R.string.kit_scope_recommended_banner
        )
        KitScopeMode.UNRESTRICTED -> BannerStyle(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            icon = Icons.Rounded.Public,
            textRes = R.string.kit_scope_unrestricted_banner
        )
    }

    Surface(
        color = containerColor,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = stringResource(textRes),
                style = MaterialTheme.typography.bodySmall,
                color = contentColor
            )
        }
    }
}

private data class BannerStyle(
    val containerColor: androidx.compose.ui.graphics.Color,
    val contentColor: androidx.compose.ui.graphics.Color,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val textRes: Int
)
