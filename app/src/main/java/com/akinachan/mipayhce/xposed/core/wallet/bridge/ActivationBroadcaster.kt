package com.akinachan.mipayhce.xposed.core.wallet.bridge

import android.content.Context
import android.content.Intent
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.enhance.EnhanceServiceClient
import com.akinachan.mipayhce.enhance.ResolvedEnhancedCard
import com.akinachan.mipayhce.xposed.MiPayHceModule
import io.github.libxposed.api.XposedModule

/**
 * Broadcasts HCE activation/deactivation intents to the adapter's NFC packages
 * and delivers selection/deselection lifecycle notifications to Extended HCE providers.
 */
internal class ActivationBroadcaster(
    private val module: XposedModule,
    private val nfcPackages: Set<String>
) {
    @Volatile
    private var activeEnhancedCard: ResolvedEnhancedCard? = null

    fun activateStandardCard(
        context: Context?,
        card: InjectedHceCard,
        persistent: Boolean = false
    ) {
        if (context == null) return
        clearActiveEnhancedCard(context)
        sendActiveHceBroadcast(context, card, persistent)
    }

    fun activateEnhancedCard(
        context: Context?,
        resolved: ResolvedEnhancedCard,
        persistent: Boolean = false
    ) {
        val prev = activeEnhancedCard
        if (prev != null && prev.syntheticAid != resolved.syntheticAid && context != null) {
            notifyEnhancedDeselected(context, prev)
        }
        activeEnhancedCard = resolved
        if (context == null) return
        EnhanceServiceClient.notifyCardSelectedAsync(
            context = context,
            authority = resolved.service.enhanceAuthority,
            serviceName = resolved.service.serviceClassName,
            cardId = resolved.card.cardId
        )
        sendActiveEnhancedHceBroadcast(context, resolved, persistent)
    }

    fun deactivate(context: Context?, persistent: Boolean = false) {
        if (context == null) return
        clearActiveEnhancedCard(context)
        sendClearHceBroadcast(context, persistent)
    }

    private fun clearActiveEnhancedCard(context: Context) {
        val prev = activeEnhancedCard ?: return
        activeEnhancedCard = null
        notifyEnhancedDeselected(context, prev)
    }

    private fun notifyEnhancedDeselected(context: Context, resolved: ResolvedEnhancedCard) {
        EnhanceServiceClient.notifyCardDeselectedAsync(
            context = context,
            authority = resolved.service.enhanceAuthority,
            serviceName = resolved.service.serviceClassName,
            cardId = resolved.card.cardId
        )
    }

    private fun sendActiveHceBroadcast(context: Context, card: InjectedHceCard, persistent: Boolean) {
        val baseIntent = Intent(SharedConstants.ACTION_SET_ACTIVE_HCE).apply {
            putExtra(SharedConstants.EXTRA_ACTIVE, true)
            putExtra(SharedConstants.EXTRA_PERSISTENT, persistent)
            putExtra(SharedConstants.EXTRA_PACKAGE_NAME, card.packageName)
            putExtra(SharedConstants.EXTRA_SERVICE_NAME, card.serviceClassName)
            putExtra(SharedConstants.EXTRA_CARD_ID, card.id)
            putExtra(SharedConstants.EXTRA_SYNTHETIC_AID, card.syntheticAid)
            putExtra(SharedConstants.EXTRA_CARD_NAME, card.cardName)
            putStringArrayListExtra(SharedConstants.EXTRA_AIDS, ArrayList(card.aids))
            card.activeUidProfile?.uidHex?.let { uidHex ->
                putExtra(SharedConstants.EXTRA_CUSTOM_UID, uidHex)
            }
        }
        sendToNfcPackages(context, baseIntent)
    }

    private fun sendActiveEnhancedHceBroadcast(
        context: Context,
        resolved: ResolvedEnhancedCard,
        persistent: Boolean
    ) {
        val baseIntent = Intent(SharedConstants.ACTION_SET_ACTIVE_HCE).apply {
            putExtra(SharedConstants.EXTRA_ACTIVE, true)
            putExtra(SharedConstants.EXTRA_PERSISTENT, persistent)
            putExtra(SharedConstants.EXTRA_PACKAGE_NAME, resolved.service.packageName)
            putExtra(SharedConstants.EXTRA_SERVICE_NAME, resolved.service.serviceClassName)
            putExtra(SharedConstants.EXTRA_CARD_ID, resolved.card.cardId)
            putExtra(SharedConstants.EXTRA_SYNTHETIC_AID, resolved.syntheticAid)
            putExtra(SharedConstants.EXTRA_CARD_NAME, resolved.card.displayName)
            putExtra(SharedConstants.EXTRA_ENHANCE_AUTHORITY, resolved.service.enhanceAuthority)
            putStringArrayListExtra(SharedConstants.EXTRA_AIDS, ArrayList(resolved.service.aids))
            resolved.card.normalizedUidHex?.let { uidHex ->
                putExtra(SharedConstants.EXTRA_CUSTOM_UID, uidHex)
            }
            resolved.card.normalizedAtsHex?.let { atsHex ->
                putExtra(SharedConstants.EXTRA_CUSTOM_ATS, atsHex)
            }
        }
        sendToNfcPackages(context, baseIntent)
    }

    private fun sendClearHceBroadcast(context: Context, persistent: Boolean) {
        sendToNfcPackages(context, Intent(SharedConstants.ACTION_SET_ACTIVE_HCE).apply {
            putExtra(SharedConstants.EXTRA_ACTIVE, false)
            putExtra(SharedConstants.EXTRA_PERSISTENT, persistent)
        })
    }

    private fun sendToNfcPackages(context: Context, baseIntent: Intent) {
        for (pkg in nfcPackages) {
            try {
                context.sendBroadcast(Intent(baseIntent).setPackage(pkg))
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Broadcast to $pkg failed", t)
            }
        }
    }
}
