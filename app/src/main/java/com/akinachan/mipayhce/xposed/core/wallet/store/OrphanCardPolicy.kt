package com.akinachan.mipayhce.xposed.core.wallet.store

import android.content.Context
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.core.port.WalletInjectionPort
import io.github.libxposed.api.XposedModule
import java.util.concurrent.Executors

/**
 * Single-threaded debounced reconciler that computes deletion / disabled predicates
 * (including the confirmedEnhancedKeys guard) and delegates ROM-specific storage cleanup
 * to [WalletInjectionPort.cleanupOrphanCards].
 */
internal class OrphanCardPolicy(
    private val module: XposedModule,
    private val cardStore: WalletCardStore,
    private val walletPort: WalletInjectionPort
) {
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var lastReconcileMs: Long = 0L

    private val reconcileLock = Any()
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MiPayHCE-GC").apply { isDaemon = true }
    }

    fun attachContext(context: Context?, triggerReconcile: Boolean = false) {
        if (context != null) {
            appContext = context.applicationContext ?: context
        }
        if (triggerReconcile) {
            scheduleReconcile()
        }
    }

    fun scheduleReconcile(force: Boolean = false) {
        val ctx = appContext ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastReconcileMs < RECONCILE_DEBOUNCE_MS) {
            return
        }
        lastReconcileMs = now
        executor.execute {
            reconcile(ctx)
        }
    }

    private fun reconcile(context: Context) {
        synchronized(reconcileLock) {
            val validAllStandardAids = cardStore.getAllCards().map { it.syntheticAid }.toSet()
            val validEnabledStandardAids = cardStore.getEnabledCards().map { it.syntheticAid }.toSet()
            val configuredEnhancedKeys = cardStore.getAllEnhancedServices().map { it.serviceKey }.toSet()
            val enabledEnhancedKeys = cardStore.getEnabledEnhancedServices().map { it.serviceKey }.toSet()
            val validEnhancedAids = cardStore.getCachedEnhancedCards().map { it.syntheticAid }.toSet()
            val confirmedEnhancedKeys = cardStore.getConfirmedEnhancedServiceKeys()

            val isDeleted: (String) -> Boolean = { cardId ->
                if (!SharedConstants.isSyntheticAid(cardId)) {
                    false
                } else if (cardId.startsWith(SharedConstants.ENHANCED_AID_PREFIX)) {
                    val serviceKey = cardId
                        .removePrefix(SharedConstants.ENHANCED_AID_PREFIX)
                        .substringBeforeLast(':')
                    when {
                        serviceKey !in configuredEnhancedKeys -> true
                        // Only GC missing enhanced cards once get_cards succeeded in this session.
                        serviceKey in confirmedEnhancedKeys && cardId !in validEnhancedAids -> true
                        else -> false
                    }
                } else {
                    cardId !in validAllStandardAids
                }
            }

            val isDisabledOrDeleted: (String) -> Boolean = { cardId ->
                if (!SharedConstants.isSyntheticAid(cardId)) {
                    false
                } else if (isDeleted(cardId)) {
                    true
                } else if (cardId.startsWith(SharedConstants.ENHANCED_AID_PREFIX)) {
                    val serviceKey = cardId
                        .removePrefix(SharedConstants.ENHANCED_AID_PREFIX)
                        .substringBeforeLast(':')
                    serviceKey !in enabledEnhancedKeys
                } else {
                    cardId !in validEnabledStandardAids
                }
            }

            try {
                walletPort.cleanupOrphanCards(context, isDeleted, isDisabledOrDeleted)
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "OrphanCardPolicy cleanup failed", t)
            }
        }
    }

    companion object {
        private const val RECONCILE_DEBOUNCE_MS = 500L
    }
}
