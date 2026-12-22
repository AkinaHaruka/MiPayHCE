package com.akinachan.mipayhce.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.Style
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.akinachan.mipayhce.R
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.ui.components.CardCoverPreview
import com.akinachan.mipayhce.ui.components.CustomUidBadge
import com.akinachan.mipayhce.ui.components.ForcedFingerprintBadge
import com.akinachan.mipayhce.ui.components.UnlockRequiredBadge
import com.akinachan.mipayhce.ui.sheets.UidProfilesBottomSheet

@Composable
fun CardsTab(
    modifier: Modifier = Modifier,
    cards: List<InjectedHceCard>,
    coverBitmaps: Map<String, Bitmap>,
    forcedFpServices: Set<String>,
    onToggleEnabled: (InjectedHceCard, Boolean) -> Unit,
    onEdit: (InjectedHceCard) -> Unit,
    onDelete: (InjectedHceCard) -> Unit,
    onSelectUidProfile: (String, String?) -> Unit,
    onSaveUidProfile: (String, String?, String, String) -> Boolean,
    onDeleteUidProfile: (String, String) -> Unit,
    onGoToScanner: () -> Unit
) {
    var uidSheetCardId by remember { mutableStateOf<String?>(null) }

    if (cards.isEmpty()) {
        Box(
            modifier = modifier.padding(24.dp),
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
                                imageVector = Icons.Rounded.Style,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(20.dp))
                    Text(
                        text = stringResource(R.string.empty_cards_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.empty_cards_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(24.dp))
                    Button(onClick = onGoToScanner) {
                        Icon(Icons.Rounded.Nfc, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.action_go_to_scanner))
                    }
                }
            }
        }
        return
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        items(cards, key = { it.id }) { card ->
            InjectedCardItem(
                card = card,
                coverBitmap = card.coverFileName?.let { coverBitmaps[it] },
                isForcedFp = card.serviceKey in forcedFpServices,
                onToggleEnabled = { onToggleEnabled(card, it) },
                onManageUid = { uidSheetCardId = card.id },
                onEdit = { onEdit(card) },
                onDelete = { onDelete(card) }
            )
        }
        item { Spacer(Modifier.height(12.dp)) }
    }

    val sheetCard = uidSheetCardId?.let { id -> cards.firstOrNull { it.id == id } }
    if (sheetCard != null) {
        UidProfilesBottomSheet(
            card = sheetCard,
            onSelectProfile = { profileId -> onSelectUidProfile(sheetCard.id, profileId) },
            onSaveProfile = { profileId, name, hex -> onSaveUidProfile(sheetCard.id, profileId, name, hex) },
            onDeleteProfile = { profileId -> onDeleteUidProfile(sheetCard.id, profileId) },
            onDismiss = { uidSheetCardId = null }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InjectedCardItem(
    card: InjectedHceCard,
    coverBitmap: Bitmap?,
    isForcedFp: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onManageUid: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    ElevatedCard(
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (card.enabled) 1f else 0.65f)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            CardCoverPreview(
                cardName = card.cardName,
                subtitle = card.packageName,
                accentColor = card.accentColor,
                coverBitmap = coverBitmap,
                aidCount = card.aids.size
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = card.serviceClassName.substringAfterLast('.'),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (card.enabled) {
                            stringResource(R.string.card_status_enabled)
                        } else {
                            stringResource(R.string.card_status_disabled)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val activeUid = card.activeUidProfile
                    if (isForcedFp || card.requireDeviceUnlock || activeUid != null) {
                        Spacer(Modifier.height(4.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            if (isForcedFp) {
                                ForcedFingerprintBadge()
                            } else if (card.requireDeviceUnlock) {
                                UnlockRequiredBadge()
                            }
                            if (activeUid != null) {
                                CustomUidBadge(profile = activeUid)
                            }
                        }
                    }
                }
                IconButton(onClick = onManageUid) {
                    Icon(
                        Icons.Rounded.Memory,
                        contentDescription = stringResource(R.string.action_manage_uid),
                        tint = if (card.activeUidProfile != null) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Rounded.Edit, contentDescription = stringResource(R.string.action_edit_card))
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Rounded.DeleteOutline,
                        contentDescription = stringResource(R.string.action_delete_card),
                        tint = MaterialTheme.colorScheme.error
                    )
                }
                Switch(
                    checked = card.enabled,
                    onCheckedChange = onToggleEnabled
                )
            }
        }
    }
}
