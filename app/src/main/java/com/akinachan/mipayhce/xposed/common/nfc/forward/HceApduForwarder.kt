package com.akinachan.mipayhce.xposed.common.nfc.forward

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.UserHandle
import android.util.Log
import com.akinachan.mipayhce.enhance.EnhanceServiceClient
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.nfc.state.ActiveHceTarget
import io.github.libxposed.api.XposedModule
import java.util.ArrayDeque
import java.util.concurrent.Executors

class HceApduForwarder(
    private val module: XposedModule,
    private val context: Context,
    private val target: ActiveHceTarget,
    private val onResponse: (ByteArray) -> Unit,
    private val onApduResponseSent: ((ByteArray) -> Unit)? = null
) {
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingQueue = ArrayDeque<ByteArray>()
    private var boundMessenger: Messenger? = null
    private var serviceMessenger: Messenger? = null
    private var isBound = false
    private var isBinding = false

    private val replyMessenger = Messenger(object : Handler(replyLooper) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_RESPONSE_APDU -> {
                    val response = msg.data?.getByteArray("data")
                    if (response != null && response.isNotEmpty()) {
                        onResponse(response)
                        try {
                            onApduResponseSent?.invoke(response)
                        } catch (t: Throwable) {
                            module.log(Log.WARN, MiPayHceModule.TAG, "onApduResponseSent callback failed", t)
                        }
                    }
                }

                MSG_UNHANDLED -> {
                    onResponse(SW_UNKNOWN_ERROR)
                }
            }
        }
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val messenger = service?.let { Messenger(it) }
            val authority = target.enhanceAuthority
            if (messenger != null && !authority.isNullOrBlank()) {
                synchronized(lock) {
                    boundMessenger = messenger
                    serviceMessenger = null
                    isBinding = false
                    isBound = true
                }
                // Target process is now bound & alive via system NFC; ensure on_card_selected
                // is delivered before forwarding any queued APDU to HostApduService.
                selectionExecutor.execute {
                    val delivered = EnhanceServiceClient.notifyCardSelectedSync(
                        context = context,
                        authority = authority,
                        serviceName = target.serviceName,
                        cardId = target.cardId
                    )
                    if (!delivered) {
                        module.log(
                            Log.WARN,
                            MiPayHceModule.TAG,
                            "Post-bind on_card_selected failed for $authority (${target.cardId})"
                        )
                    }
                    val queued: List<ByteArray> = synchronized(lock) {
                        if (!isBound || boundMessenger !== messenger) {
                            return@execute
                        }
                        serviceMessenger = messenger
                        ArrayList(pendingQueue).also { pendingQueue.clear() }
                    }
                    module.log(
                        Log.INFO,
                        MiPayHceModule.TAG,
                        "Bound to Enhanced HCE service $name (on_card_selected=$delivered, flushing ${queued.size} APDU(s))"
                    )
                    for (apdu in queued) {
                        sendCommand(messenger, apdu)
                    }
                }
                return
            }

            val queued: List<ByteArray>
            synchronized(lock) {
                boundMessenger = messenger
                serviceMessenger = messenger
                isBinding = false
                isBound = messenger != null
                queued = ArrayList(pendingQueue)
                pendingQueue.clear()
            }
            if (messenger != null) {
                module.log(Log.INFO, MiPayHceModule.TAG, "Bound to HCE service $name (flushing ${queued.size} APDU(s))")
                for (apdu in queued) {
                    sendCommand(messenger, apdu)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(lock) {
                boundMessenger = null
                serviceMessenger = null
                isBound = false
                isBinding = false
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Disconnected from HCE service $name")
        }
    }

    fun matches(other: ActiveHceTarget): Boolean {
        return target.packageName == other.packageName &&
            target.serviceName == other.serviceName &&
            target.cardId == other.cardId &&
            target.enhanceAuthority == other.enhanceAuthority
    }

    fun prepareBind() {
        synchronized(lock) {
            if (isBound || isBinding) return
            isBinding = true
        }
        mainHandler.post { bindInternal() }
    }

    fun forwardApdu(apdu: ByteArray) {
        val messenger: Messenger = synchronized(lock) {
            val current = serviceMessenger
            if (current == null) {
                pendingQueue.addLast(apdu.copyOf())
                if (!isBinding && !isBound) {
                    isBinding = true
                    mainHandler.post { bindInternal() }
                }
                return
            }
            current
        }
        sendCommand(messenger, apdu)
    }

    fun onDeactivated() {
        val messenger: Messenger?
        synchronized(lock) {
            pendingQueue.clear()
            messenger = serviceMessenger ?: boundMessenger
        }
        if (messenger != null) {
            try {
                val msg = Message.obtain(null, MSG_DEACTIVATED, HostApduService.DEACTIVATION_LINK_LOSS, 0)
                messenger.send(msg)
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to send MSG_DEACTIVATED", t)
            }
        }
    }

    fun unbind() {
        val shouldUnbind: Boolean
        synchronized(lock) {
            pendingQueue.clear()
            shouldUnbind = isBound || isBinding
            boundMessenger = null
            serviceMessenger = null
            isBound = false
            isBinding = false
        }
        if (shouldUnbind) {
            mainHandler.post {
                try {
                    context.unbindService(connection)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun sendCommand(messenger: Messenger, apdu: ByteArray) {
        try {
            val msg = Message.obtain(null, MSG_COMMAND_APDU).apply {
                data = Bundle().apply { putByteArray("data", apdu) }
                replyTo = replyMessenger
            }
            messenger.send(msg)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to send APDU to HCE service", t)
            onResponse(SW_UNKNOWN_ERROR)
        }
    }

    private fun bindInternal() {
        val intent = Intent(HostApduService.SERVICE_INTERFACE).apply {
            component = ComponentName(target.packageName, target.serviceName)
        }
        val flags = Context.BIND_AUTO_CREATE or Context.BIND_INCLUDE_CAPABILITIES
        val bound = tryBindAsCurrentUser(intent, flags) ?: try {
            context.bindService(intent, connection, flags)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "bindService failed for ${intent.component}", t)
            false
        }
        if (!bound) {
            synchronized(lock) {
                isBinding = false
                pendingQueue.clear()
            }
            module.log(Log.ERROR, MiPayHceModule.TAG, "Unable to bind ${intent.component}")
            onResponse(SW_UNKNOWN_ERROR)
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
            bindAsUser.invoke(context, intent, connection, flags, userHandle) as? Boolean
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val MSG_COMMAND_APDU = 0
        private const val MSG_RESPONSE_APDU = 1
        private const val MSG_DEACTIVATED = 2
        private const val MSG_UNHANDLED = 3
        private val SW_UNKNOWN_ERROR = byteArrayOf(0x6F.toByte(), 0x00.toByte())

        private val replyLooper: Looper by lazy {
            HandlerThread("MiPayHCE-Reply", Process.THREAD_PRIORITY_DISPLAY).apply {
                isDaemon = true
                start()
            }.looper
        }

        private val selectionExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "MiPayHCE-SelectSync").apply { isDaemon = true }
        }
    }
}
