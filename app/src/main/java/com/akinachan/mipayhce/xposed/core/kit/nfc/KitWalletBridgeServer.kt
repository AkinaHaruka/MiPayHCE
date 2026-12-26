package com.akinachan.mipayhce.xposed.core.kit.nfc

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.kit.MiPayHCEKitConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.kit.INfcKitBridge
import com.akinachan.mipayhce.xposed.common.kit.ITsmKitBridge
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ConcurrentHashMap

internal class KitWalletBridgeServer(
    private val module: XposedModule,
    private val allowedWalletPackages: Set<String>,
    private val onChargeButtonPressedCallback: (cardId: String) -> Unit
) {
    private data class BalanceOverlayEntry(
        val ownerModuleKey: String,
        val balanceFen: Long,
        val showRechargeButton: Boolean
    )

    private val bridgeLock = Any()

    @Volatile
    private var expectedWalletUid: Int = -1

    @Volatile
    private var walletBridge: ITsmKitBridge? = null

    private var walletDeathRecipient: IBinder.DeathRecipient? = null

    // Volatile in-memory balance overlays only; never persisted to disk.
    private val balanceOverlays = ConcurrentHashMap<String, BalanceOverlayEntry>()

    private val nfcBridgeStub = object : INfcKitBridge.Stub() {
        override fun onChargeButtonPressed(cardId: String?) {
            val callingUid = Binder.getCallingUid()
            val expectedUid = expectedWalletUid
            if (expectedUid < 0 || callingUid != expectedUid) {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "KitWalletBridgeServer: rejected unauthorized onChargeButtonPressed from uid=$callingUid (expected=$expectedUid)"
                )
                return
            }
            val normalizedId = cardId?.trim().orEmpty()
            if (normalizedId.isEmpty()) return
            try {
                onChargeButtonPressedCallback(normalizedId)
            } catch (t: Throwable) {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "KitWalletBridgeServer: onChargeButtonPressed callback failed for $normalizedId",
                    t
                )
            }
        }
    }

    fun onRegisterBroadcastReceived(context: Context?, intent: Intent) {
        if (intent.action != SharedConstants.ACTION_REGISTER_TSM_KIT_BRIDGE) return
        val ctx = context?.applicationContext ?: context ?: return

        val identity = extractIdentityPendingIntent(intent)
        val creatorPkg = identity?.creatorPackage
        if (identity == null || creatorPkg.isNullOrEmpty() || creatorPkg !in allowedWalletPackages) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "KitWalletBridgeServer: rejected wallet bridge broadcast from disallowed package (pkg=$creatorPkg, allowed=$allowedWalletPackages)"
            )
            return
        }

        val resolvedWalletUid = try {
            ctx.packageManager.getPackageUid(creatorPkg, 0)
        } catch (t: Throwable) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "KitWalletBridgeServer: unable to resolve UID for $creatorPkg",
                t
            )
            return
        }

        if (identity.creatorUid != resolvedWalletUid) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "KitWalletBridgeServer: rejected unauthenticated wallet bridge broadcast (pkg=$creatorPkg, uid=${identity.creatorUid}, expectedUid=$resolvedWalletUid)"
            )
            return
        }

        val bundle = intent.getBundleExtra(SharedConstants.EXTRA_TSM_KIT_BRIDGE_BUNDLE)
        val rawBinder = bundle?.getBinder(SharedConstants.EXTRA_TSM_KIT_BRIDGE_BINDER)
        val bridge = ITsmKitBridge.Stub.asInterface(rawBinder)
        if (bridge == null) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "KitWalletBridgeServer: wallet bridge broadcast missing valid ITsmKitBridge binder"
            )
            return
        }

        val deathRecipient = IBinder.DeathRecipient {
            clearBridgeIfMatching(bridge)
            module.log(Log.INFO, MiPayHceModule.TAG, "KitWalletBridgeServer: wallet bridge died; cleared connection")
        }

        val attached = synchronized(bridgeLock) {
            unlinkCurrentLocked()
            try {
                bridge.asBinder().linkToDeath(deathRecipient, 0)
                expectedWalletUid = resolvedWalletUid
                walletBridge = bridge
                walletDeathRecipient = deathRecipient
                true
            } catch (e: RemoteException) {
                module.log(Log.WARN, MiPayHceModule.TAG, "KitWalletBridgeServer: wallet bridge already dead on registration", e)
                false
            }
        }

        if (!attached) return

        module.log(
            Log.INFO,
            MiPayHceModule.TAG,
            "KitWalletBridgeServer: authenticated wallet bridge connected (pkg=$creatorPkg, uid=$resolvedWalletUid, overlays=${balanceOverlays.size})"
        )

        val token = Binder.clearCallingIdentity()
        try {
            bridge.onNfcConnected(nfcBridgeStub)
            bridge.syncBalanceOverlays(buildOverlayBundles())
        } catch (e: DeadObjectException) {
            clearBridgeIfMatching(bridge)
            module.log(Log.WARN, MiPayHceModule.TAG, "KitWalletBridgeServer: wallet bridge died during initial sync", e)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "KitWalletBridgeServer: initial sync to wallet failed", t)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    fun showTransactionResult(
        cardId: String,
        success: Boolean,
        hasAmount: Boolean,
        amountFen: Long,
        message: String?
    ): Int {
        val bridge = walletBridge
        if (bridge == null || !bridge.asBinder().isBinderAlive) {
            if (bridge != null) clearBridgeIfMatching(bridge)
            return MiPayHCEKitConstants.RESULT_ERR_TSM_UNAVAILABLE
        }
        return try {
            bridge.showTransactionResult(cardId, success, hasAmount, amountFen, message)
            MiPayHCEKitConstants.RESULT_OK
        } catch (e: DeadObjectException) {
            clearBridgeIfMatching(bridge)
            module.log(Log.WARN, MiPayHceModule.TAG, "KitWalletBridgeServer: wallet dead on showTransactionResult", e)
            MiPayHCEKitConstants.RESULT_ERR_TSM_UNAVAILABLE
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "KitWalletBridgeServer: showTransactionResult failed", t)
            MiPayHCEKitConstants.RESULT_ERR_TSM_UNAVAILABLE
        }
    }

    fun updateCardBalance(
        ownerModuleKey: String,
        cardId: String,
        showBalance: Boolean,
        balanceFen: Long,
        showRechargeButton: Boolean
    ): Int {
        if (showBalance) {
            balanceOverlays[cardId] = BalanceOverlayEntry(
                ownerModuleKey = ownerModuleKey,
                balanceFen = balanceFen,
                showRechargeButton = showRechargeButton
            )
        } else {
            balanceOverlays.remove(cardId)
        }

        val bridge = walletBridge
        if (bridge != null) {
            try {
                bridge.updateCardBalance(cardId, showBalance, balanceFen, showRechargeButton)
            } catch (e: DeadObjectException) {
                clearBridgeIfMatching(bridge)
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "KitWalletBridgeServer: updateCardBalance forward failed", t)
            }
        }
        return MiPayHCEKitConstants.RESULT_OK
    }

    fun clearBalancesOwnedBy(ownerModuleKey: String) {
        val removedCardIds = ArrayList<String>()
        for ((cardId, entry) in balanceOverlays.entries) {
            if (entry.ownerModuleKey == ownerModuleKey) {
                if (balanceOverlays.remove(cardId, entry)) {
                    removedCardIds.add(cardId)
                }
            }
        }
        if (removedCardIds.isEmpty()) return

        val bridge = walletBridge ?: return
        val token = Binder.clearCallingIdentity()
        try {
            for (cardId in removedCardIds) {
                try {
                    bridge.updateCardBalance(cardId, false, 0L, false)
                } catch (e: DeadObjectException) {
                    clearBridgeIfMatching(bridge)
                    break
                } catch (t: Throwable) {
                    module.log(
                        Log.WARN,
                        MiPayHceModule.TAG,
                        "KitWalletBridgeServer: failed to clear balance overlay for $cardId",
                        t
                    )
                }
            }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun buildOverlayBundles(): List<Bundle> {
        val result = ArrayList<Bundle>(balanceOverlays.size)
        for ((cardId, entry) in balanceOverlays.entries) {
            result.add(
                Bundle().apply {
                    putString(SharedConstants.KIT_OVERLAY_KEY_CARD_ID, cardId)
                    putLong(SharedConstants.KIT_OVERLAY_KEY_BALANCE_FEN, entry.balanceFen)
                    putBoolean(SharedConstants.KIT_OVERLAY_KEY_SHOW_RECHARGE, entry.showRechargeButton)
                }
            )
        }
        return result
    }

    private fun clearBridgeIfMatching(target: ITsmKitBridge) {
        synchronized(bridgeLock) {
            if (walletBridge?.asBinder() === target.asBinder()) {
                unlinkCurrentLocked()
            }
        }
    }

    private fun unlinkCurrentLocked() {
        val current = walletBridge
        val recipient = walletDeathRecipient
        walletBridge = null
        walletDeathRecipient = null
        if (current != null && recipient != null) {
            try {
                current.asBinder().unlinkToDeath(recipient, 0)
            } catch (_: Throwable) {
            }
        }
    }

    private fun extractIdentityPendingIntent(intent: Intent): PendingIntent? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(SharedConstants.EXTRA_TSM_KIT_IDENTITY, PendingIntent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(SharedConstants.EXTRA_TSM_KIT_IDENTITY)
            }
        } catch (_: Throwable) {
            null
        }
    }
}
