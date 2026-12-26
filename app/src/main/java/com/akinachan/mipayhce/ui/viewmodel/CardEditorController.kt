package com.akinachan.mipayhce.ui.viewmodel

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.akinachan.mipayhce.R
import com.akinachan.mipayhce.data.bridge.RemoteCoverStore
import com.akinachan.mipayhce.data.bridge.XposedServiceBridge
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.media.CoverImageUtils
import com.akinachan.mipayhce.data.model.HceServiceInfo
import com.akinachan.mipayhce.data.model.InjectedHceCard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

data class EditorState(
    val editingCard: InjectedHceCard? = null,
    val targetService: HceServiceInfo? = null,
    val cardName: String = "",
    val accentColor: Int = SharedConstants.PRESET_ACCENT_COLORS.first(),
    val existingCoverFileName: String? = null,
    val pendingCoverBitmap: Bitmap? = null,
    val clearCover: Boolean = false
)

internal class CardEditorController(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val onSnackbar: (String) -> Unit
) {
    private val _editorState = MutableStateFlow<EditorState?>(null)
    val editorState: StateFlow<EditorState?> = _editorState.asStateFlow()

    fun openAdd(service: HceServiceInfo) {
        val defaultName = service.serviceLabel.ifBlank { service.appName }
        val colorIndex = (service.uniqueKey.hashCode() and 0x7FFFFFFF) % SharedConstants.PRESET_ACCENT_COLORS.size
        _editorState.value = EditorState(
            targetService = service,
            cardName = defaultName,
            accentColor = SharedConstants.PRESET_ACCENT_COLORS[colorIndex]
        )
    }

    fun openEdit(card: InjectedHceCard) {
        _editorState.value = EditorState(
            editingCard = card,
            cardName = card.cardName,
            accentColor = card.accentColor,
            existingCoverFileName = card.coverFileName
        )
    }

    fun dismiss() {
        _editorState.value = null
    }

    fun updateName(name: String) {
        _editorState.value = _editorState.value?.copy(cardName = name)
    }

    fun updateAccentColor(color: Int) {
        _editorState.value = _editorState.value?.copy(accentColor = color)
    }

    fun clearCover() {
        _editorState.value = _editorState.value?.copy(
            pendingCoverBitmap = null,
            clearCover = true
        )
    }

    fun setCoverFromUri(uri: Uri) {
        scope.launch {
            val cropped = withContext(Dispatchers.IO) {
                CoverImageUtils.decodeAndCenterCrop(appContext, uri)
            }
            if (cropped != null) {
                _editorState.value = _editorState.value?.copy(
                    pendingCoverBitmap = cropped,
                    clearCover = false
                )
            } else {
                onSnackbar(appContext.getString(R.string.msg_cover_read_failed))
            }
        }
    }

    fun commit(
        currentCards: List<InjectedHceCard>,
        currentBitmaps: Map<String, Bitmap>,
        onCommitted: (List<InjectedHceCard>, Map<String, Bitmap>) -> Unit
    ) {
        val state = _editorState.value ?: return
        val name = state.cardName.trim()
        if (name.isEmpty()) {
            onSnackbar(appContext.getString(R.string.msg_card_name_empty))
            return
        }

        scope.launch {
            val editing = state.editingCard
            val service = state.targetService
            val cardId = editing?.id ?: UUID.randomUUID().toString().replace("-", "").take(16)
            var finalCoverFileName = if (state.clearCover) null else state.existingCoverFileName
            val updatedBitmaps = currentBitmaps.toMutableMap()

            withContext(Dispatchers.IO) {
                if (state.clearCover && !state.existingCoverFileName.isNullOrBlank()) {
                    RemoteCoverStore.deleteCoverImage(appContext, state.existingCoverFileName)
                    updatedBitmaps.remove(state.existingCoverFileName)
                }
                val newBmp = state.pendingCoverBitmap
                if (newBmp != null) {
                    val fileName = "cover_${cardId}_${System.currentTimeMillis()}.jpg"
                    val oldFileName = state.existingCoverFileName
                    if (RemoteCoverStore.saveCoverImage(appContext, fileName, newBmp)) {
                        if (!oldFileName.isNullOrBlank() && oldFileName != fileName) {
                            RemoteCoverStore.deleteCoverImage(appContext, oldFileName)
                            updatedBitmaps.remove(oldFileName)
                        }
                        finalCoverFileName = fileName
                        updatedBitmaps[fileName] = newBmp
                    }
                }
            }

            val updatedCards = if (editing != null) {
                currentCards.map { card ->
                    if (card.id == editing.id) {
                        card.copy(
                            cardName = name,
                            accentColor = state.accentColor,
                            coverFileName = finalCoverFileName
                        )
                    } else {
                        card
                    }
                }
            } else if (service != null) {
                val inheritedProfiles = currentCards
                    .firstOrNull { it.serviceKey == service.uniqueKey }
                    ?.uidProfiles
                    .orEmpty()
                currentCards + InjectedHceCard(
                    id = cardId,
                    cardName = name,
                    packageName = service.packageName,
                    serviceClassName = service.serviceClassName,
                    aids = service.aids,
                    coverFileName = finalCoverFileName,
                    accentColor = state.accentColor,
                    enabled = true,
                    requireDeviceUnlock = service.requireDeviceUnlock,
                    uidProfiles = inheritedProfiles
                )
            } else {
                currentCards
            }

            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveCards(appContext, updatedCards)
            }

            onCommitted(updatedCards, updatedBitmaps)
            _editorState.value = null
            onSnackbar(
                if (editing != null) {
                    appContext.getString(R.string.msg_card_updated)
                } else {
                    appContext.getString(R.string.msg_card_added)
                }
            )
        }
    }
}
