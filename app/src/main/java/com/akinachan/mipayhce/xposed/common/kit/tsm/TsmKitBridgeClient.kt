package com.akinachan.mipayhce.xposed.common.kit.tsm

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.kit.INfcKitBridge
import com.akinachan.mipayhce.xposed.common.kit.ITsmKitBridge
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicReference

internal data class TransactionResultRequest(
    val cardId: String,
    val success: Boolean,
    val hasAmount: Boolean,
    val amountFen: Long,
    val message: String
)

/**
 * Runs inside `com.miui.tsmclient` to maintain a bidirectional AIDL bridge with `com.android.nfc`
 * (and `com.google.android.nfc`).
 */
internal class TsmKitBridgeClient(
    private val module: XposedModule,
    private val overlayStore: TsmKitOverlayStore
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var nfcBridge: INfcKitBridge? = null

    private var linkedBinder: IBinder? = null
    private var linkedDeathRecipient: IBinder.DeathRecipient? = null

    @Volatile
    private var lastRegisterElapsedMs: Long = 0L

    private val pendingChargeCardId = AtomicReference<String?>(null)

    @Volatile
    var onBalanceUpdated: ((String?) -> Unit)? = null

    @Volatile
    var onTransactionResult: ((TransactionResultRequest) -> Unit)? = null

    private val stub: ITsmKitBridge.Stub = object : ITsmKitBridge.Stub() {
        override fun onNfcConnected(nfcBridge: INfcKitBridge?) {
            handleNfcConnected(nfcBridge)
        }

        override fun showTransactionResult(
            cardId: String?,
            success: Boolean,
            hasAmount: Boolean,
            amountFen: Long,
            message: String?
        ) {
            if (!SharedConstants.isSyntheticAid(cardId)) return
            val request = TransactionResultRequest(
                cardId = cardId!!,
                success = success,
                hasAmount = hasAmount,
                amountFen = amountFen,
                message = message.orEmpty()
            )
            mainHandler.post {
                try {
                    onTransactionResult?.invoke(request)
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "TsmKitBridgeClient onTransactionResult failed", t)
                }
            }
        }

        override fun updateCardBalance(
            cardId: String?,
            showBalance: Boolean,
            balanceFen: Long,
            showRechargeButton: Boolean
        ) {
            if (!SharedConstants.isSyntheticAid(cardId)) return
            val targetId = cardId!!
            overlayStore.update(
                cardId = targetId,
                showBalance = showBalance,
                balanceFen = balanceFen,
                showRechargeButton = showRechargeButton
            )
            mainHandler.post {
                try {
                    onBalanceUpdated?.invoke(targetId)
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "TsmKitBridgeClient onBalanceUpdated failed", t)
                }
            }
        }

        override fun syncBalanceOverlays(overlays: MutableList<Bundle>?) {
            val parsed = HashMap<String, CardBalanceOverlay>()
            if (overlays != null) {
                for (bundle in overlays) {
                    val cardId = bundle.getString(SharedConstants.KIT_OVERLAY_KEY_CARD_ID)
                    if (!SharedConstants.isSyntheticAid(cardId)) continue
                    val balanceFen = bundle.getLong(SharedConstants.KIT_OVERLAY_KEY_BALANCE_FEN, 0L)
                    val showRecharge = bundle.getBoolean(SharedConstants.KIT_OVERLAY_KEY_SHOW_RECHARGE, false)
                    parsed[cardId!!] = CardBalanceOverlay(
                        balanceFen = balanceFen,
                        showRechargeButton = showRecharge
                    )
                }
            }
            overlayStore.replaceAll(parsed)
            mainHandler.post {
                try {
                    onBalanceUpdated?.invoke(null)
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "TsmKitBridgeClient syncBalanceOverlays callback failed", t)
                }
            }
        }
    }

    fun ensureRegistered(context: Context?, force: Boolean = false) {
        val ctx = context?.applicationContext ?: appContext ?: return
        appContext = ctx

        val current = nfcBridge
        if (!force && current != null && current.asBinder().isBinderAlive) {
            return
        }

        val now = SystemClock.elapsedRealtime()
        synchronized(stateLock) {
            if (!force && now - lastRegisterElapsedMs < REGISTER_DEBOUNCE_MS) {
                return
            }
            lastRegisterElapsedMs = now
        }

        sendRegistrationBroadcast(ctx)
    }

    fun notifyChargeButtonPressed(context: Context?, cardId: String) {
        if (context != null) {
            appContext = context.applicationContext
        }
        val bridge = nfcBridge
        if (bridge != null && bridge.asBinder().isBinderAlive) {
            try {
                bridge.onChargeButtonPressed(cardId)
                return
            } catch (e: RemoteException) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to send charge button event; re-registering", e)
                clearBridgeLocked(bridge.asBinder())
            }
        }

        pendingChargeCardId.set(cardId)
        ensureRegistered(context, force = true)
    }

    private fun handleNfcConnected(bridge: INfcKitBridge?) {
        val binder = bridge?.asBinder()
        synchronized(stateLock) {
            unlinkCurrentLocked()
            nfcBridge = bridge
            if (binder != null) {
                val recipient = IBinder.DeathRecipient {
                    module.log(Log.INFO, MiPayHceModule.TAG, "NFC Kit bridge died; scheduling re-registration")
                    clearBridgeLocked(binder)
                    scheduleReRegisterAfterDeath()
                }
                try {
                    binder.linkToDeath(recipient, 0)
                    linkedBinder = binder
                    linkedDeathRecipient = recipient
                } catch (e: RemoteException) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "NFC Kit bridge already dead on connect", e)
                    nfcBridge = null
                    scheduleReRegisterAfterDeath()
                    return
                }
            }
        }

        if (bridge != null) {
            module.log(Log.INFO, MiPayHceModule.TAG, "Connected to NFC Kit bridge")
            val queued = pendingChargeCardId.getAndSet(null)
            if (queued != null) {
                try {
                    bridge.onChargeButtonPressed(queued)
                } catch (e: RemoteException) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "Failed to flush queued charge button press", e)
                    pendingChargeCardId.compareAndSet(null, queued)
                    clearBridgeLocked(bridge.asBinder())
                    scheduleReRegisterAfterDeath()
                }
            }
        }
    }

    private fun clearBridgeLocked(expectedBinder: IBinder?) {
        synchronized(stateLock) {
            if (expectedBinder == null || nfcBridge?.asBinder() === expectedBinder) {
                unlinkCurrentLocked()
                nfcBridge = null
                lastRegisterElapsedMs = 0L
            }
        }
    }

    private fun unlinkCurrentLocked() {
        val binder = linkedBinder
        val recipient = linkedDeathRecipient
        linkedBinder = null
        linkedDeathRecipient = null
        if (binder != null && recipient != null) {
            try {
                binder.unlinkToDeath(recipient, 0)
            } catch (_: Throwable) {
            }
        }
    }

    private fun scheduleReRegisterAfterDeath() {
        for (delayMs in RE_REGISTER_DELAYS_MS) {
            mainHandler.postDelayed({
                val current = nfcBridge
                if (current == null || !current.asBinder().isBinderAlive) {
                    ensureRegistered(appContext, force = true)
                }
            }, delayMs)
        }
    }

    private fun sendRegistrationBroadcast(appCtx: Context) {
        val identity = try {
            PendingIntent.getBroadcast(
                appCtx,
                0,
                Intent(ACTION_KIT_IDENTITY).setPackage(appCtx.packageName),
                PendingIntent.FLAG_IMMUTABLE
            )
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to build TSM Kit identity PendingIntent", t)
            return
        }

        val bridgeBundle = Bundle().apply {
            putBinder(SharedConstants.EXTRA_TSM_KIT_BRIDGE_BINDER, stub.asBinder())
        }
        val baseIntent = Intent(SharedConstants.ACTION_REGISTER_TSM_KIT_BRIDGE).apply {
            putExtra(SharedConstants.EXTRA_TSM_KIT_IDENTITY, identity)
            putExtra(SharedConstants.EXTRA_TSM_KIT_BRIDGE_BUNDLE, bridgeBundle)
        }

        for (pkg in listOf(SharedConstants.PKG_ANDROID_NFC, SharedConstants.PKG_GOOGLE_NFC)) {
            try {
                appCtx.sendBroadcast(Intent(baseIntent).setPackage(pkg))
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "TSM Kit bridge registration broadcast to $pkg failed", t)
            }
        }
    }

    companion object {
        private const val ACTION_KIT_IDENTITY = "com.akinachan.mipayhce.KIT_IDENTITY"
        private const val REGISTER_DEBOUNCE_MS = 1_500L
        private val RE_REGISTER_DELAYS_MS = longArrayOf(800L, 3_000L)
    }
}
