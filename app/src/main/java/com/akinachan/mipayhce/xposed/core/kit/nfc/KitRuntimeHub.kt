package com.akinachan.mipayhce.xposed.core.kit.nfc

import android.content.Context
import android.content.Intent
import com.akinachan.mipayhce.kit.KitScopeMatcher
import com.akinachan.mipayhce.xposed.core.nfc.state.ActiveHceTarget
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal class KitRuntimeHub(
    private val module: XposedModule,
    private val allowedWalletPackages: Set<String>,
    private val currentTargetProvider: () -> ActiveHceTarget?
) {
    private val attached = AtomicBoolean(false)
    private val reconcileLock = Any()

    @Volatile
    private var appContext: Context? = null

    private val walletBridgeServer = KitWalletBridgeServer(
        module = module,
        allowedWalletPackages = allowedWalletPackages,
        onChargeButtonPressedCallback = ::onChargeButtonPressed
    )

    private val configStore = KitConfigStore(
        module = module,
        onModulesUpdated = ::reconcileModules
    )

    private val connections = ConcurrentHashMap<String, KitModuleConnection>()

    fun attachContext(context: Context) {
        val ctx = context.applicationContext ?: context
        appContext = ctx
        if (attached.compareAndSet(false, true)) {
            configStore.attachContext(ctx)
        }
    }

    fun onWalletBridgeBroadcastReceived(context: Context?, intent: Intent) {
        walletBridgeServer.onRegisterBroadcastReceived(context ?: appContext, intent)
    }

    fun onCardSelected(cardId: String, serviceKey: String) {
        val normalizedKey = normalizeServiceKey(serviceKey)
        for (conn in connections.values) {
            if (conn.matchesServiceKey(normalizedKey)) {
                conn.dispatchCardSelected(cardId)
            }
        }
    }

    fun onCardDeselected(cardId: String, serviceKey: String) {
        val normalizedKey = normalizeServiceKey(serviceKey)
        for (conn in connections.values) {
            if (conn.matchesServiceKey(normalizedKey)) {
                conn.dispatchCardDeselected(cardId)
            }
        }
    }

    fun onCardActived(cardId: String, serviceKey: String) {
        val normalizedKey = normalizeServiceKey(serviceKey)
        for (conn in connections.values) {
            if (conn.matchesServiceKey(normalizedKey)) {
                conn.dispatchCardActived(cardId)
            }
        }
    }

    fun onCardDeactived(cardId: String, serviceKey: String) {
        val normalizedKey = normalizeServiceKey(serviceKey)
        for (conn in connections.values) {
            if (conn.matchesServiceKey(normalizedKey)) {
                conn.dispatchCardDeactived(cardId)
            }
        }
    }

    fun onPhoneReceivedApdu(cardId: String, serviceKey: String, apdu: ByteArray) {
        val normalizedKey = normalizeServiceKey(serviceKey)
        var apduCopy: ByteArray? = null
        for (conn in connections.values) {
            if (conn.matchesServiceKey(normalizedKey)) {
                val copy = apduCopy ?: apdu.copyOf().also { apduCopy = it }
                conn.dispatchPhoneReceivedApdu(cardId, copy)
            }
        }
    }

    fun onPhoneSentApdu(cardId: String, serviceKey: String, apdu: ByteArray) {
        val normalizedKey = normalizeServiceKey(serviceKey)
        var apduCopy: ByteArray? = null
        for (conn in connections.values) {
            if (conn.matchesServiceKey(normalizedKey)) {
                val copy = apduCopy ?: apdu.copyOf().also { apduCopy = it }
                conn.dispatchPhoneSentApdu(cardId, copy)
            }
        }
    }

    fun onChargeButtonPressed(cardId: String) {
        val serviceKey = configStore.resolveServiceKey(cardId) ?: return
        val normalizedKey = normalizeServiceKey(serviceKey)
        for (conn in connections.values) {
            if (conn.matchesServiceKey(normalizedKey)) {
                conn.dispatchChargeButtonPressed(cardId)
            }
        }
    }

    private fun reconcileModules(resolvedModules: List<ResolvedKitModule>) {
        synchronized(reconcileLock) {
            val ctx = appContext ?: return
            val desiredByKey = resolvedModules.associateBy { it.moduleKey }

            val existingKeys = connections.keys.toList()
            for (key in existingKeys) {
                val desired = desiredByKey[key]
                val existing = connections[key] ?: continue
                if (desired == null || existing.uid != desired.uid) {
                    connections.remove(key)
                    existing.unloadAndUnbind()
                }
            }

            for (desired in resolvedModules) {
                val existing = connections[desired.moduleKey]
                if (existing != null) {
                    existing.updateConfig(desired)
                } else {
                    val conn = KitModuleConnection(
                        module = module,
                        context = ctx,
                        initialModule = desired,
                        configStore = configStore,
                        walletBridgeServer = walletBridgeServer,
                        currentTargetProvider = currentTargetProvider
                    )
                    connections[desired.moduleKey] = conn
                    conn.bind()
                }
            }
        }
    }

    private fun normalizeServiceKey(serviceKey: String): String =
        KitScopeMatcher.normalizeServiceKey(serviceKey) ?: serviceKey
}
