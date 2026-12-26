package com.akinachan.mipayhce.kit

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

abstract class MiPayHCEKitService : Service() {

    @Volatile
    protected var kitHost: MiPayHCEKitHost? = null
        private set

    @Volatile
    protected var hostApiVersion: Int = 0
        private set

    private val loaded = AtomicBoolean(false)

    private val callbackExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MiPayHCEKit-Callback").apply { isDaemon = true }
    }

    private val binder = object : IMiPayHCEKitModule.Stub() {
        override fun onModuleLoaded(host: IMiPayHCEKitHost?, hostApiVersion: Int) {
            enqueueCallback("onModuleLoaded") {
                this@MiPayHCEKitService.kitHost = host?.let(::MiPayHCEKitHost)
                this@MiPayHCEKitService.hostApiVersion = hostApiVersion
                if (loaded.compareAndSet(false, true)) {
                    this@MiPayHCEKitService.onModuleLoaded()
                }
            }
        }

        override fun onModuleUnloaded() {
            dispatchUnloadIfNeeded()
        }

        override fun onCardSelected(cardId: String?) {
            val id = cardId ?: return
            enqueueCallback("onCardSelected") {
                this@MiPayHCEKitService.onCardSelected(id)
            }
        }

        override fun onCardDeselected(cardId: String?) {
            val id = cardId ?: return
            enqueueCallback("onCardDeselected") {
                this@MiPayHCEKitService.onCardDeselected(id)
            }
        }

        override fun onCardActived(cardId: String?) {
            val id = cardId ?: return
            enqueueCallback("onCardActived") {
                this@MiPayHCEKitService.onCardActived(id)
            }
        }

        override fun onCardDeactived(cardId: String?) {
            val id = cardId ?: return
            enqueueCallback("onCardDeactived") {
                this@MiPayHCEKitService.onCardDeactived(id)
            }
        }

        override fun onPhoneReceivedApdu(cardId: String?, apdu: ByteArray?) {
            val id = cardId ?: return
            val data = apdu ?: return
            enqueueCallback("onPhoneReceivedApdu") {
                this@MiPayHCEKitService.onPhoneReceivedApdu(id, data)
            }
        }

        override fun onPhoneSentApdu(cardId: String?, apdu: ByteArray?) {
            val id = cardId ?: return
            val data = apdu ?: return
            enqueueCallback("onPhoneSentApdu") {
                this@MiPayHCEKitService.onPhoneSentApdu(id, data)
            }
        }

        override fun onChargeButtonPressed(cardId: String?) {
            val id = cardId ?: return
            enqueueCallback("onChargeButtonPressed") {
                this@MiPayHCEKitService.onChargeButtonPressed(id)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        val action = intent?.action
        if (action != null && action != MiPayHCEKitConstants.ACTION_MODULE_SERVICE) {
            return null
        }
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        dispatchUnloadIfNeeded()
        return false
    }

    override fun onDestroy() {
        dispatchUnloadIfNeeded()
        callbackExecutor.shutdown()
        super.onDestroy()
    }

    open fun onModuleLoaded() {}

    open fun onModuleUnloaded() {}

    open fun onCardSelected(cardId: String) {}

    open fun onCardDeselected(cardId: String) {}

    open fun onCardActived(cardId: String) {}

    open fun onCardDeactived(cardId: String) {}

    open fun onPhoneReceivedApdu(cardId: String, apdu: ByteArray) {}

    open fun onPhoneSentApdu(cardId: String, apdu: ByteArray) {}

    open fun onChargeButtonPressed(cardId: String) {}

    protected fun launchActivity(intent: Intent): Int {
        val host = kitHost ?: return MiPayHCEKitConstants.RESULT_ERR_NOT_CONNECTED
        return host.startActivity(intent)
    }

    protected fun launchService(intent: Intent, foreground: Boolean = false): Int {
        val host = kitHost ?: return MiPayHCEKitConstants.RESULT_ERR_NOT_CONNECTED
        return host.startService(intent, foreground)
    }

    protected fun showTransactionResult(
        cardId: String,
        success: Boolean,
        amountFen: Long? = null,
        message: String? = null
    ): Int {
        val host = kitHost ?: return MiPayHCEKitConstants.RESULT_ERR_NOT_CONNECTED
        return host.showTransactionResult(cardId, success, amountFen, message)
    }

    protected fun showTransactionSuccess(
        cardId: String,
        amountFen: Long? = null,
        message: String? = null
    ): Int {
        val host = kitHost ?: return MiPayHCEKitConstants.RESULT_ERR_NOT_CONNECTED
        return host.showTransactionSuccess(cardId, amountFen, message)
    }

    protected fun showTransactionFailure(
        cardId: String,
        amountFen: Long? = null,
        message: String? = null
    ): Int {
        val host = kitHost ?: return MiPayHCEKitConstants.RESULT_ERR_NOT_CONNECTED
        return host.showTransactionFailure(cardId, amountFen, message)
    }

    protected fun updateCardBalance(
        cardId: String,
        balanceFen: Long,
        showRechargeButton: Boolean = false
    ): Int {
        val host = kitHost ?: return MiPayHCEKitConstants.RESULT_ERR_NOT_CONNECTED
        return host.updateCardBalance(cardId, balanceFen, showRechargeButton)
    }

    protected fun clearCardBalance(cardId: String): Int {
        val host = kitHost ?: return MiPayHCEKitConstants.RESULT_ERR_NOT_CONNECTED
        return host.clearCardBalance(cardId)
    }

    protected fun getScopedCards(): List<MiPayHCEKitCardInfo> {
        return kitHost?.getScopedCards().orEmpty()
    }

    private fun dispatchUnloadIfNeeded() {
        enqueueCallback("onModuleUnloaded") {
            try {
                if (loaded.compareAndSet(true, false)) {
                    this@MiPayHCEKitService.onModuleUnloaded()
                }
            } finally {
                kitHost = null
                hostApiVersion = 0
            }
        }
    }

    private fun enqueueCallback(callbackName: String, block: () -> Unit) {
        try {
            callbackExecutor.execute {
                try {
                    block()
                } catch (t: Throwable) {
                    Log.e(TAG, "Unhandled exception in $callbackName", t)
                }
            }
        } catch (_: RejectedExecutionException) {
            // Service is already shutting down; ignore late binder callbacks.
        }
    }

    private companion object {
        const val TAG = "MiPayHCEKitService"
    }
}
