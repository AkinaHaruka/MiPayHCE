package com.akinachan.mipayhce.xposed.core.nfc.wake

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.nfc.cardemulation.HostApduService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ResultReceiver
import android.os.UserHandle
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.enhance.EnhanceProtocol
import com.akinachan.mipayhce.xposed.MiPayHceModule
import io.github.libxposed.api.XposedModule

/**
 * Runs inside the system NFC service process.
 * Uses the system NFC service's HostApduService bind capability to transiently wake
 * non-running Extended HCE apps so ContentProvider queries can succeed under strict
 * background process restrictions.
 */
internal class EnhanceHceWakeHelper(private val module: XposedModule) {

    private class WakeSession(
        val serviceKey: String,
        val component: ComponentName,
        val connection: ServiceConnection
    ) {
        var connected: Boolean = false
        var released: Boolean = false
        val waiters: MutableList<ResultReceiver> = ArrayList()
        var timeoutRunnable: Runnable? = null
        var unbindRunnable: Runnable? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessions = HashMap<String, WakeSession>()

    fun onWakeBroadcastReceived(context: Context?, intent: Intent) {
        if (intent.action != SharedConstants.ACTION_WAKE_ENHANCE_HCE) return
        val resultReceiver = extractResultReceiver(intent)
        val appContext = context?.applicationContext ?: context
        val pkg = intent.getStringExtra(SharedConstants.EXTRA_PACKAGE_NAME)?.trim()
        val svc = intent.getStringExtra(SharedConstants.EXTRA_SERVICE_NAME)?.trim()

        if (appContext == null || pkg.isNullOrEmpty() || svc.isNullOrEmpty()) {
            sendResult(resultReceiver, Activity.RESULT_CANCELED)
            return
        }

        val component = ComponentName(pkg, svc)
        if (!isDeclaredEnhancedHceService(appContext, component)) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "Rejected wake request for non-enhanced HCE component: ${component.flattenToShortString()}"
            )
            sendResult(resultReceiver, Activity.RESULT_CANCELED)
            return
        }

        mainHandler.post {
            wakeOnMainThread(appContext, component, resultReceiver)
        }
    }

    private fun wakeOnMainThread(
        context: Context,
        component: ComponentName,
        resultReceiver: ResultReceiver?
    ) {
        val serviceKey = "${component.packageName}/${component.className}"
        val existing = sessions[serviceKey]
        if (existing != null && !existing.released) {
            if (existing.connected) {
                scheduleAutoUnbind(context, existing)
                sendResult(resultReceiver, Activity.RESULT_OK)
                return
            }
            if (resultReceiver != null) {
                existing.waiters.add(resultReceiver)
            }
            return
        }

        lateinit var session: WakeSession
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                mainHandler.post {
                    if (session.released) {
                        safeUnbind(context, this)
                        return@post
                    }
                    session.connected = true
                    session.timeoutRunnable?.let(mainHandler::removeCallbacks)
                    session.timeoutRunnable = null
                    module.log(Log.INFO, MiPayHceModule.TAG, "Woke Extended HCE service: $serviceKey")
                    notifyWaiters(session, Activity.RESULT_OK)
                    scheduleAutoUnbind(context, session)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                mainHandler.post {
                    if (session.released) return@post
                    module.log(Log.INFO, MiPayHceModule.TAG, "Wake binding disconnected: $serviceKey")
                    releaseSession(context, session, Activity.RESULT_CANCELED)
                }
            }

            override fun onBindingDied(name: ComponentName?) {
                mainHandler.post {
                    if (session.released) return@post
                    releaseSession(context, session, Activity.RESULT_CANCELED)
                }
            }

            override fun onNullBinding(name: ComponentName?) {
                mainHandler.post {
                    if (session.released) return@post
                    releaseSession(context, session, Activity.RESULT_CANCELED)
                }
            }
        }

        session = WakeSession(serviceKey, component, connection)
        if (resultReceiver != null) {
            session.waiters.add(resultReceiver)
        }
        sessions[serviceKey] = session

        val bindIntent = Intent(HostApduService.SERVICE_INTERFACE).apply {
            this.component = component
        }
        val flags = Context.BIND_AUTO_CREATE or Context.BIND_INCLUDE_CAPABILITIES
        val bound = tryBindAsCurrentUser(context, bindIntent, connection, flags) ?: try {
            context.bindService(bindIntent, connection, flags)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Wake bindService failed for $serviceKey", t)
            false
        }

        if (!bound) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Wake bindService returned false for $serviceKey")
            releaseSession(context, session, Activity.RESULT_CANCELED)
            return
        }

        val timeoutRunnable = Runnable {
            if (!session.released && !session.connected) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Wake bind timed out for $serviceKey")
                releaseSession(context, session, Activity.RESULT_CANCELED)
            }
        }
        session.timeoutRunnable = timeoutRunnable
        mainHandler.postDelayed(timeoutRunnable, BIND_TIMEOUT_MS)
    }

    private fun scheduleAutoUnbind(context: Context, session: WakeSession) {
        session.unbindRunnable?.let(mainHandler::removeCallbacks)
        val unbindRunnable = Runnable {
            releaseSession(context, session, Activity.RESULT_OK)
        }
        session.unbindRunnable = unbindRunnable
        mainHandler.postDelayed(unbindRunnable, HOLD_WINDOW_MS)
    }

    private fun releaseSession(context: Context, session: WakeSession, pendingResultCode: Int) {
        if (session.released) return
        session.released = true
        session.timeoutRunnable?.let(mainHandler::removeCallbacks)
        session.timeoutRunnable = null
        session.unbindRunnable?.let(mainHandler::removeCallbacks)
        session.unbindRunnable = null
        if (sessions[session.serviceKey] === session) {
            sessions.remove(session.serviceKey)
        }
        notifyWaiters(session, pendingResultCode)
        safeUnbind(context, session.connection)
    }

    private fun notifyWaiters(session: WakeSession, resultCode: Int) {
        if (session.waiters.isEmpty()) return
        val copy = ArrayList(session.waiters)
        session.waiters.clear()
        for (receiver in copy) {
            sendResult(receiver, resultCode)
        }
    }

    private fun sendResult(receiver: ResultReceiver?, resultCode: Int) {
        if (receiver == null) return
        try {
            receiver.send(resultCode, null)
        } catch (_: Throwable) {
        }
    }

    private fun safeUnbind(context: Context, connection: ServiceConnection) {
        try {
            context.unbindService(connection)
        } catch (_: Throwable) {
        }
    }

    private fun isDeclaredEnhancedHceService(context: Context, component: ComponentName): Boolean {
        return try {
            val pm = context.packageManager
            val queryIntent = Intent(HostApduService.SERVICE_INTERFACE).apply {
                this.component = component
            }
            val flags = PackageManager.GET_META_DATA or PackageManager.MATCH_ALL
            val matches = pm.queryIntentServices(queryIntent, flags)
            matches.any { ri ->
                val si = ri.serviceInfo ?: return@any false
                si.packageName == component.packageName &&
                    si.name == component.className &&
                    si.metaData?.containsKey(EnhanceProtocol.META_DATA_ENHANCE) == true
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to verify enhanced HCE service $component", t)
            false
        }
    }

    private fun tryBindAsCurrentUser(
        context: Context,
        intent: Intent,
        connection: ServiceConnection,
        flags: Int
    ): Boolean? {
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

    private fun extractResultReceiver(intent: Intent): ResultReceiver? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(SharedConstants.EXTRA_RESULT_RECEIVER, ResultReceiver::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(SharedConstants.EXTRA_RESULT_RECEIVER)
            }
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val BIND_TIMEOUT_MS = 3_000L
        private const val HOLD_WINDOW_MS = 4_000L
    }
}
