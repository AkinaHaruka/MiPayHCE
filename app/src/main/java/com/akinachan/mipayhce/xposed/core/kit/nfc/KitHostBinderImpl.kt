package com.akinachan.mipayhce.xposed.core.kit.nfc

import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.UserHandle
import android.util.Log
import com.akinachan.mipayhce.kit.IMiPayHCEKitHost
import com.akinachan.mipayhce.kit.MiPayHCEKitConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import io.github.libxposed.api.XposedModule
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean

internal class KitHostBinderImpl(
    private val module: XposedModule,
    private val context: Context,
    private val moduleKey: String,
    private val expectedUid: Int,
    private val configStore: KitConfigStore,
    private val walletBridgeServer: KitWalletBridgeServer
) : IMiPayHCEKitHost.Stub() {

    private val active = AtomicBoolean(true)

    fun invalidate() {
        active.set(false)
    }

    override fun startActivity(intent: Intent?): Int = withAuthorizedModule { liveModule ->
        if (intent == null || intent.selector != null) {
            return@withAuthorizedModule MiPayHCEKitConstants.RESULT_ERR_INVALID_ARGUMENT
        }
        val component = intent.component
        if (component == null || component.packageName.isBlank() || component.className.isBlank()) {
            return@withAuthorizedModule MiPayHCEKitConstants.RESULT_ERR_MISSING_COMPONENT
        }
        if (component.packageName !in liveModule.allowedLaunchPackages) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "KitHost[$moduleKey]: startActivity denied for ${component.flattenToShortString()} (allowed=${liveModule.allowedLaunchPackages})"
            )
            return@withAuthorizedModule MiPayHCEKitConstants.RESULT_ERR_SCOPE_DENIED
        }

        val safeIntent = cloneExplicitIntent(intent, component, addNewTask = true)
        val token = Binder.clearCallingIdentity()
        try {
            startActivityForCurrentUser(safeIntent)
            MiPayHCEKitConstants.RESULT_OK
        } catch (t: Throwable) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "KitHost[$moduleKey]: startActivity failed for ${component.flattenToShortString()}",
                t
            )
            MiPayHCEKitConstants.RESULT_ERR_LAUNCH_FAILED
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun startService(intent: Intent?, foreground: Boolean): Int = withAuthorizedModule { liveModule ->
        if (intent == null || intent.selector != null) {
            return@withAuthorizedModule MiPayHCEKitConstants.RESULT_ERR_INVALID_ARGUMENT
        }
        val component = intent.component
        if (component == null || component.packageName.isBlank() || component.className.isBlank()) {
            return@withAuthorizedModule MiPayHCEKitConstants.RESULT_ERR_MISSING_COMPONENT
        }
        if (component.packageName !in liveModule.allowedLaunchPackages) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "KitHost[$moduleKey]: startService denied for ${component.flattenToShortString()} (allowed=${liveModule.allowedLaunchPackages})"
            )
            return@withAuthorizedModule MiPayHCEKitConstants.RESULT_ERR_SCOPE_DENIED
        }

        val safeIntent = cloneExplicitIntent(intent, component, addNewTask = false)
        val token = Binder.clearCallingIdentity()
        try {
            val started = startServiceForCurrentUser(safeIntent, foreground)
            if (started != null) {
                MiPayHCEKitConstants.RESULT_OK
            } else {
                MiPayHCEKitConstants.RESULT_ERR_LAUNCH_FAILED
            }
        } catch (t: Throwable) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "KitHost[$moduleKey]: startService(fg=$foreground) failed for ${component.flattenToShortString()}",
                t
            )
            MiPayHCEKitConstants.RESULT_ERR_LAUNCH_FAILED
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun showTransactionResult(
        cardId: String?,
        success: Boolean,
        hasAmount: Boolean,
        amountFen: Long,
        message: String?
    ): Int = withAuthorizedModule { liveModule ->
        val id = cardId?.trim().orEmpty()
        if (id.isEmpty()) {
            return@withAuthorizedModule MiPayHCEKitConstants.RESULT_ERR_INVALID_ARGUMENT
        }
        val serviceKey = configStore.resolveServiceKey(id)
        if (serviceKey == null || serviceKey !in liveModule.effectiveServiceKeys) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "KitHost[$moduleKey]: showTransactionResult scope denied for cardId=$id (serviceKey=$serviceKey)"
            )
            return@withAuthorizedModule MiPayHCEKitConstants.RESULT_ERR_SCOPE_DENIED
        }

        val token = Binder.clearCallingIdentity()
        try {
            walletBridgeServer.showTransactionResult(id, success, hasAmount, amountFen, message)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun updateCardBalance(
        cardId: String?,
        showBalance: Boolean,
        balanceFen: Long,
        showRechargeButton: Boolean
    ): Int = withAuthorizedModule { liveModule ->
        val id = cardId?.trim().orEmpty()
        if (id.isEmpty()) {
            return@withAuthorizedModule MiPayHCEKitConstants.RESULT_ERR_INVALID_ARGUMENT
        }
        val serviceKey = configStore.resolveServiceKey(id)
        if (serviceKey == null || serviceKey !in liveModule.effectiveServiceKeys) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "KitHost[$moduleKey]: updateCardBalance scope denied for cardId=$id (serviceKey=$serviceKey)"
            )
            return@withAuthorizedModule MiPayHCEKitConstants.RESULT_ERR_SCOPE_DENIED
        }

        val token = Binder.clearCallingIdentity()
        try {
            walletBridgeServer.updateCardBalance(
                ownerModuleKey = liveModule.moduleKey,
                cardId = id,
                showBalance = showBalance,
                balanceFen = balanceFen,
                showRechargeButton = showRechargeButton
            )
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun getScopedCards(): MutableList<Bundle> {
        val liveModule = resolveAuthorizedModule() ?: return mutableListOf()
        val token = Binder.clearCallingIdentity()
        return try {
            val cards = configStore.getScopedCardsForModule(liveModule)
            ArrayList<Bundle>(cards.size).apply {
                for (card in cards) {
                    add(card.toBundle())
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "KitHost[$moduleKey]: getScopedCards failed", t)
            mutableListOf()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun resolveAuthorizedModule(): ResolvedKitModule? {
        if (!active.get()) return null
        val callingUid = Binder.getCallingUid()
        if (callingUid != expectedUid) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "KitHost[$moduleKey]: unauthorized caller uid=$callingUid (expected=$expectedUid)"
            )
            return null
        }
        val liveModule = configStore.getResolvedModule(moduleKey) ?: return null
        if (liveModule.uid != callingUid) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "KitHost[$moduleKey]: live module UID mismatch callingUid=$callingUid, liveUid=${liveModule.uid}"
            )
            return null
        }
        return liveModule
    }

    private inline fun withAuthorizedModule(block: (ResolvedKitModule) -> Int): Int {
        if (!active.get()) return MiPayHCEKitConstants.RESULT_ERR_NOT_CONNECTED
        val callingUid = Binder.getCallingUid()
        if (callingUid != expectedUid) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "KitHost[$moduleKey]: unauthorized caller uid=$callingUid (expected=$expectedUid)"
            )
            return MiPayHCEKitConstants.RESULT_ERR_UNAUTHORIZED
        }
        val liveModule = configStore.getResolvedModule(moduleKey)
            ?: return MiPayHCEKitConstants.RESULT_ERR_NOT_CONNECTED
        if (liveModule.uid != callingUid) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "KitHost[$moduleKey]: live module UID mismatch callingUid=$callingUid, liveUid=${liveModule.uid}"
            )
            return MiPayHCEKitConstants.RESULT_ERR_UNAUTHORIZED
        }
        return block(liveModule)
    }

    private fun cloneExplicitIntent(
        source: Intent,
        component: ComponentName,
        addNewTask: Boolean
    ): Intent {
        return Intent().apply {
            action = source.action
            val data = source.data
            val type = source.type
            when {
                data != null && type != null -> setDataAndType(data, type)
                data != null -> setData(data)
                type != null -> setType(type)
            }
            source.categories?.forEach { addCategory(it) }
            putExtras(source)
            this.component = component
            val sanitizedFlags = source.flags and STRIPPED_URI_GRANT_FLAGS.inv()
            flags = if (addNewTask) {
                sanitizedFlags or Intent.FLAG_ACTIVITY_NEW_TASK
            } else {
                sanitizedFlags
            }
        }
    }

    private fun startActivityForCurrentUser(intent: Intent) {
        val userHandle = getCurrentUserHandle()
        if (userHandle != null) {
            try {
                val method = Context::class.java.getMethod(
                    "startActivityAsUser",
                    Intent::class.java,
                    UserHandle::class.java
                )
                method.invoke(context, intent, userHandle)
                return
            } catch (ite: InvocationTargetException) {
                val cause = ite.targetException ?: ite
                if (cause is ActivityNotFoundException) {
                    throw cause
                }
                module.log(Log.WARN, MiPayHceModule.TAG, "KitHost[$moduleKey]: startActivityAsUser failed, falling back", cause)
            } catch (_: NoSuchMethodException) {
                // Fall back to Context.startActivity
            }
        }
        context.startActivity(intent)
    }

    private fun startServiceForCurrentUser(intent: Intent, foreground: Boolean): ComponentName? {
        val userHandle = getCurrentUserHandle()
        val methodName = if (foreground) "startForegroundServiceAsUser" else "startServiceAsUser"
        if (userHandle != null) {
            try {
                val method = Context::class.java.getMethod(
                    methodName,
                    Intent::class.java,
                    UserHandle::class.java
                )
                return method.invoke(context, intent, userHandle) as? ComponentName
            } catch (ite: InvocationTargetException) {
                val cause = ite.targetException ?: ite
                module.log(Log.WARN, MiPayHceModule.TAG, "KitHost[$moduleKey]: $methodName failed, falling back", cause)
            } catch (_: NoSuchMethodException) {
                // Fall back to Context.startForegroundService / startService
            }
        }
        return if (foreground) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    private fun getCurrentUserHandle(): UserHandle? {
        return try {
            val currentUserId = ActivityManager::class.java
                .getDeclaredMethod("getCurrentUser")
                .invoke(null) as? Int ?: return null
            UserHandle::class.java
                .getDeclaredMethod("of", Int::class.javaPrimitiveType)
                .invoke(null, currentUserId) as? UserHandle
        } catch (_: Throwable) {
            null
        }
    }

    private companion object {
        const val STRIPPED_URI_GRANT_FLAGS =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
    }
}
