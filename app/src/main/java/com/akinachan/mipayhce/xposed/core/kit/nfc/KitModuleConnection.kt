package com.akinachan.mipayhce.xposed.core.kit.nfc

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.UserHandle
import android.util.Log
import com.akinachan.mipayhce.kit.IMiPayHCEKitModule
import com.akinachan.mipayhce.kit.KitScopeMatcher
import com.akinachan.mipayhce.kit.MiPayHCEKitConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.core.nfc.state.ActiveHceTarget
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

internal class KitModuleConnection(
    private val module: XposedModule,
    private val context: Context,
    initialModule: ResolvedKitModule,
    private val configStore: KitConfigStore,
    private val walletBridgeServer: KitWalletBridgeServer,
    private val currentTargetProvider: () -> ActiveHceTarget?
) {
    @Volatile
    private var currentModule: ResolvedKitModule = initialModule

    @Volatile
    private var moduleBinder: IMiPayHCEKitModule? = null

    @Volatile
    private var hostBinder: KitHostBinderImpl? = null

    private val unloaded = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isBoundOrBinding = false
    private var reconnectAttempt = 0

    private val shortName: String = initialModule.serviceClassName
        .substringAfterLast('.')
        .take(16)
        .ifEmpty { "Module" }

    private val dispatchExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MiPayHCEKit-Disp-$shortName").apply { isDaemon = true }
    }

    val moduleKey: String
        get() = currentModule.moduleKey

    val uid: Int
        get() = currentModule.uid

    private val reconnectRunnable = Runnable {
        if (unloaded.get()) return@Runnable
        if (moduleBinder != null) return@Runnable
        if (isBoundOrBinding) {
            safeUnbind()
            isBoundOrBinding = false
        }
        bindOnMainThread()
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            mainHandler.post {
                if (unloaded.get()) {
                    safeUnbind()
                    return@post
                }
                val binder = IMiPayHCEKitModule.Stub.asInterface(service)
                if (binder == null) {
                    module.log(
                        Log.WARN,
                        MiPayHceModule.TAG,
                        "KitModuleConnection[$moduleKey]: onServiceConnected returned non-kit binder"
                    )
                    invalidateSessionAndScheduleReconnect(unbindFirst = true)
                    return@post
                }

                mainHandler.removeCallbacks(reconnectRunnable)
                reconnectAttempt = 0

                hostBinder?.invalidate()
                val snapshot = currentModule
                val newHost = KitHostBinderImpl(
                    module = module,
                    context = context,
                    moduleKey = snapshot.moduleKey,
                    expectedUid = snapshot.uid,
                    configStore = configStore,
                    walletBridgeServer = walletBridgeServer
                )
                hostBinder = newHost
                moduleBinder = binder

                module.log(Log.INFO, MiPayHceModule.TAG, "KitModuleConnection[$moduleKey]: connected")

                submitDispatch("onModuleLoaded") {
                    binder.onModuleLoaded(newHost, MiPayHCEKitConstants.API_VERSION)
                    val target = currentTargetProvider()
                    if (target != null) {
                        val normalizedKey = KitScopeMatcher.normalizeServiceKey(target.serviceKey) ?: target.serviceKey
                        if (normalizedKey in currentModule.effectiveServiceKeys) {
                            binder.onCardSelected(target.syntheticAid)
                        }
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            mainHandler.post {
                if (unloaded.get()) return@post
                module.log(Log.INFO, MiPayHceModule.TAG, "KitModuleConnection[$moduleKey]: service disconnected")
                invalidateSessionAndScheduleReconnect(unbindFirst = false)
            }
        }

        override fun onBindingDied(name: ComponentName?) {
            mainHandler.post {
                if (unloaded.get()) return@post
                module.log(Log.WARN, MiPayHceModule.TAG, "KitModuleConnection[$moduleKey]: binding died")
                invalidateSessionAndScheduleReconnect(unbindFirst = true)
            }
        }

        override fun onNullBinding(name: ComponentName?) {
            mainHandler.post {
                if (unloaded.get()) return@post
                module.log(Log.WARN, MiPayHceModule.TAG, "KitModuleConnection[$moduleKey]: null binding")
                invalidateSessionAndScheduleReconnect(unbindFirst = true)
            }
        }
    }

    fun bind() {
        mainHandler.post {
            if (unloaded.get() || isBoundOrBinding) return@post
            bindOnMainThread()
        }
    }

    fun updateConfig(updated: ResolvedKitModule) {
        val prev = currentModule
        currentModule = updated
        if (unloaded.get() || moduleBinder == null) return

        val target = currentTargetProvider() ?: return
        val normalizedKey = KitScopeMatcher.normalizeServiceKey(target.serviceKey) ?: target.serviceKey
        val wasInScope = normalizedKey in prev.effectiveServiceKeys
        val nowInScope = normalizedKey in updated.effectiveServiceKeys
        if (wasInScope && !nowInScope) {
            dispatchCardDeselected(target.syntheticAid)
        } else if (!wasInScope && nowInScope) {
            dispatchCardSelected(target.syntheticAid)
        }
    }

    fun matchesServiceKey(serviceKey: String): Boolean =
        !unloaded.get() && serviceKey in currentModule.effectiveServiceKeys

    fun dispatchCardSelected(cardId: String) {
        if (unloaded.get() || moduleBinder == null) return
        submitDispatch("onCardSelected") {
            moduleBinder?.onCardSelected(cardId)
        }
    }

    fun dispatchCardDeselected(cardId: String) {
        if (unloaded.get() || moduleBinder == null) return
        submitDispatch("onCardDeselected") {
            moduleBinder?.onCardDeselected(cardId)
        }
    }

    fun dispatchCardActived(cardId: String) {
        if (unloaded.get() || moduleBinder == null) return
        submitDispatch("onCardActived") {
            moduleBinder?.onCardActived(cardId)
        }
    }

    fun dispatchCardDeactived(cardId: String) {
        if (unloaded.get() || moduleBinder == null) return
        submitDispatch("onCardDeactived") {
            moduleBinder?.onCardDeactived(cardId)
        }
    }

    fun dispatchPhoneReceivedApdu(cardId: String, apduCopy: ByteArray) {
        if (unloaded.get() || moduleBinder == null) return
        submitDispatch("onPhoneReceivedApdu") {
            moduleBinder?.onPhoneReceivedApdu(cardId, apduCopy)
        }
    }

    fun dispatchPhoneSentApdu(cardId: String, apduCopy: ByteArray) {
        if (unloaded.get() || moduleBinder == null) return
        submitDispatch("onPhoneSentApdu") {
            moduleBinder?.onPhoneSentApdu(cardId, apduCopy)
        }
    }

    fun dispatchChargeButtonPressed(cardId: String) {
        if (unloaded.get() || moduleBinder == null) return
        submitDispatch("onChargeButtonPressed") {
            moduleBinder?.onChargeButtonPressed(cardId)
        }
    }

    fun unloadAndUnbind() {
        if (!unloaded.compareAndSet(false, true)) return

        mainHandler.removeCallbacks(reconnectRunnable)
        hostBinder?.invalidate()
        hostBinder = null
        walletBridgeServer.clearBalancesOwnedBy(currentModule.moduleKey)

        val binder = moduleBinder
        moduleBinder = null
        if (binder != null) {
            submitDispatch("onModuleUnloaded") {
                binder.onModuleUnloaded()
            }
        }
        dispatchExecutor.shutdown()

        mainHandler.postDelayed({
            if (isBoundOrBinding) {
                safeUnbind()
                isBoundOrBinding = false
            }
        }, UNBIND_GRACE_DELAY_MS)
    }

    private fun bindOnMainThread() {
        if (unloaded.get()) return
        val snapshot = currentModule
        val intent = Intent(MiPayHCEKitConstants.ACTION_MODULE_SERVICE).apply {
            component = ComponentName(snapshot.packageName, snapshot.serviceClassName)
        }
        val flags = Context.BIND_AUTO_CREATE or Context.BIND_INCLUDE_CAPABILITIES
        val bound = tryBindAsCurrentUser(intent, flags) ?: try {
            context.bindService(intent, serviceConnection, flags)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "KitModuleConnection[$moduleKey]: bindService failed", t)
            false
        }

        if (bound) {
            isBoundOrBinding = true
        } else {
            isBoundOrBinding = false
            module.log(Log.WARN, MiPayHceModule.TAG, "KitModuleConnection[$moduleKey]: bindService returned false")
            scheduleReconnectLocked()
        }
    }

    private fun invalidateSessionAndScheduleReconnect(unbindFirst: Boolean) {
        hostBinder?.invalidate()
        hostBinder = null
        moduleBinder = null
        if (unbindFirst && isBoundOrBinding) {
            safeUnbind()
            isBoundOrBinding = false
        }
        scheduleReconnectLocked()
    }

    private fun scheduleReconnectLocked() {
        if (unloaded.get()) return
        val delayMs = RECONNECT_BACKOFF_MS[reconnectAttempt.coerceAtMost(RECONNECT_BACKOFF_MS.lastIndex)]
        reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(RECONNECT_BACKOFF_MS.lastIndex)
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, delayMs)
    }

    private fun submitDispatch(eventName: String, block: () -> Unit) {
        try {
            dispatchExecutor.execute {
                try {
                    block()
                } catch (t: Throwable) {
                    module.log(
                        Log.WARN,
                        MiPayHceModule.TAG,
                        "KitModuleConnection[$moduleKey]: $eventName dispatch failed",
                        t
                    )
                }
            }
        } catch (_: RejectedExecutionException) {
            // Executor already shut down during unload.
        }
    }

    private fun safeUnbind() {
        try {
            context.unbindService(serviceConnection)
        } catch (_: Throwable) {
        }
    }

    private fun tryBindAsCurrentUser(intent: Intent, flags: Int): Boolean? {
        return try {
            val currentUserId = ActivityManager::class.java
                .getDeclaredMethod("getCurrentUser")
                .invoke(null) as? Int ?: return null
            val userHandle = UserHandle::class.java
                .getDeclaredMethod("of", Int::class.javaPrimitiveType)
                .invoke(null, currentUserId) as? UserHandle ?: return null
            val bindAsUser = Context::class.java.getMethod(
                "bindServiceAsUser",
                Intent::class.java,
                ServiceConnection::class.java,
                Int::class.javaPrimitiveType,
                UserHandle::class.java
            )
            bindAsUser.invoke(context, intent, serviceConnection, flags, userHandle) as? Boolean
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val UNBIND_GRACE_DELAY_MS = 300L
        private val RECONNECT_BACKOFF_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L)
    }
}
