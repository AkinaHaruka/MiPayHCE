package com.akinachan.mipayhce.xposed.nfc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.model.NfcHexUtils
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.HashMap
import java.util.concurrent.atomic.AtomicBoolean

class NfcServiceHook(private val module: XposedModule) {

    @Volatile
    private var nfcContext: Context? = null

    @Volatile
    private var nfcServiceInstance: Any? = null

    private var sendDataMethod: Method? = null
    private var aidEntryCtor: Constructor<*>? = null

    @Volatile
    private var activeTarget: ActiveHceTarget? = null

    @Volatile
    private var forwarder: HceApduForwarder? = null

    @Volatile
    private var sessionIntercepted: Boolean = false

    private val receiverRegistered = AtomicBoolean(false)
    private val routingHijacked = AtomicBoolean(false)
    private val routingController = NfcRoutingController(module)

    private val expiryHandler = Handler(Looper.getMainLooper())
    private val expiryRunnable = Runnable {
        clearActiveTarget("ttl_expired")
    }

    private val activeHceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != SharedConstants.ACTION_SET_ACTIVE_HCE) return
            val isActive = intent.getBooleanExtra(SharedConstants.EXTRA_ACTIVE, false)
            if (!isActive) {
                clearActiveTarget("broadcast_clear")
                return
            }
            val pkg = intent.getStringExtra(SharedConstants.EXTRA_PACKAGE_NAME) ?: return
            val svc = intent.getStringExtra(SharedConstants.EXTRA_SERVICE_NAME) ?: return
            val cardId = intent.getStringExtra(SharedConstants.EXTRA_CARD_ID).orEmpty()
            val cardName = intent.getStringExtra(SharedConstants.EXTRA_CARD_NAME).orEmpty()
            val aids = intent.getStringArrayListExtra(SharedConstants.EXTRA_AIDS) ?: emptyList()
            val customUidHex = intent.getStringExtra(SharedConstants.EXTRA_CUSTOM_UID)
                ?.let(NfcHexUtils::normalizeHex)
                ?.takeIf(NfcHexUtils::isValidUidHex)
            val customAtsHex = intent.getStringExtra(SharedConstants.EXTRA_CUSTOM_ATS)
                ?.let(NfcHexUtils::normalizeHex)
                ?.takeIf(NfcHexUtils::isValidAtsHex)

            val target = ActiveHceTarget(
                packageName = pkg,
                serviceName = svc,
                cardId = cardId,
                cardName = cardName,
                aids = aids,
                customUidHex = customUidHex,
                customAtsHex = customAtsHex,
                activatedAtMs = System.currentTimeMillis()
            )
            activeTarget = target
            sessionIntercepted = false
            forwarder?.unbind()
            forwarder = null

            expiryHandler.removeCallbacks(expiryRunnable)
            expiryHandler.postDelayed(expiryRunnable, SharedConstants.ACTIVE_TARGET_TTL_MS)

            routingHijacked.set(true)
            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "Active HCE target set: $cardName ($pkg/$svc), aids=${aids.size}, uid=${customUidHex ?: "random(default)"}, ats=${customAtsHex ?: "default"}"
            )
            routingController.reapplyNfccRouting(
                nfcServiceProvider = { nfcServiceInstance },
                activeTargetProvider = { activeTarget },
                reason = "activate:$cardName"
            )

            try {
                ensureForwarder(target).prepareBind()
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to pre-bind HCE service", t)
            }
        }
    }

    fun install(classLoader: ClassLoader) {
        hookNfcService(classLoader)
        hookAidRoutingManager(classLoader)
        hookHostEmulationManager(classLoader)
    }

    private fun hookNfcService(classLoader: ClassLoader) {
        try {
            val nfcServiceClass = classLoader.loadClass("com.android.nfc.NfcService")

            sendDataMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "sendData" && m.parameterTypes.size == 1 && m.parameterTypes[0] == ByteArray::class.java
            }?.apply { isAccessible = true }

            routingController.isNfcEnabledMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "isNfcEnabled" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingController.getNciVersionMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "getNciVersion" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingController.computeRoutingParametersMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "computeRoutingParameters" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingController.commitRoutingMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "commitRouting" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingController.applyRoutingExtMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "applyRouting_ext" &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }?.apply { isAccessible = true }

            for (ctor in nfcServiceClass.declaredConstructors) {
                module.hook(ctor).intercept { chain ->
                    val result = chain.proceed()
                    captureNfcService(chain.thisObject, chain.args)
                    result
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "getDefaultSeSetting" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (currentValidTarget() != null) return@intercept NfcRoutingController.ROUTE_HOST
                    chain.proceed()
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "GetDefaultRouteEntry" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (currentValidTarget() != null) return@intercept NfcRoutingController.HOST_DEFAULT_ROUTE_ENTRY
                    chain.proceed()
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "getConfiguredDefaultRouteEntry" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (currentValidTarget() != null) return@intercept NfcRoutingController.HOST_DEFAULT_ROUTE_ENTRY
                    chain.proceed()
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "computeAndSetRoutingParameters" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (currentValidTarget() != null) {
                        routingController.applyHostProtocolAndTechRouting(chain.thisObject)
                        return@intercept null
                    }
                    chain.proceed()
                }
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed NfcService hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook NfcService", t)
        }
    }

    private fun hookAidRoutingManager(classLoader: ClassLoader) {
        try {
            val armClass = classLoader.loadClass("com.android.nfc.cardemulation.AidRoutingManager")
            val aidEntryClass = classLoader.loadClass("com.android.nfc.cardemulation.AidRoutingManager\$AidEntry")
            aidEntryCtor = aidEntryClass.getDeclaredConstructor(armClass).apply { isAccessible = true }

            val configureMethod = armClass.declaredMethods.firstOrNull { m ->
                m.name == "configureRouting" &&
                    m.parameterTypes.size == 2 &&
                    m.parameterTypes[0] == HashMap::class.java &&
                    m.parameterTypes[1] == Boolean::class.javaPrimitiveType
            } ?: return

            module.hook(configureMethod).intercept { chain ->
                val target = currentValidTarget() ?: return@intercept chain.proceed()
                val manager = chain.thisObject ?: return@intercept chain.proceed()
                val originalMap = chain.getArg(0) as? HashMap<*, *> ?: return@intercept chain.proceed()

                val modifiedMap = HashMap<String, Any>()
                for ((rawKey, rawValue) in originalMap) {
                    val aid = rawKey as? String ?: continue
                    val entry = rawValue ?: continue
                    val isOnHost = (ReflectUtils.getField(entry, "isOnHost") as? Boolean) == true
                    if (isOnHost) {
                        ReflectUtils.setField(entry, "route", NfcRoutingController.ROUTE_HOST)
                        ReflectUtils.setField(entry, "power", NfcRoutingController.POWER_STATE_HOST_ALL)
                        modifiedMap[aid] = entry
                    }
                }

                val ctor = aidEntryCtor
                if (ctor != null) {
                    for (rawAid in target.aids) {
                        val aid = rawAid.trim().uppercase()
                        if (aid.isEmpty()) continue
                        val entry = ctor.newInstance(manager)
                        ReflectUtils.setField(entry, "isOnHost", true)
                        ReflectUtils.setField(entry, "offHostSE", null)
                        ReflectUtils.setField(entry, "route", NfcRoutingController.ROUTE_HOST)
                        ReflectUtils.setField(entry, "power", NfcRoutingController.POWER_STATE_HOST_ALL)
                        val aidInfo = when {
                            aid.endsWith("*") -> NfcRoutingController.AID_INFO_PREFIX
                            aid.endsWith("#") -> NfcRoutingController.AID_INFO_SUBSET
                            else -> NfcRoutingController.AID_INFO_EXACT
                        }
                        ReflectUtils.setField(entry, "aidInfo", aidInfo)
                        modifiedMap[aid] = entry
                    }
                }

                chain.proceed(arrayOf<Any?>(modifiedMap, true))
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed AidRoutingManager hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook AidRoutingManager", t)
        }
    }

    private fun hookHostEmulationManager(classLoader: ClassLoader) {
        try {
            val hemClass = classLoader.loadClass("com.android.nfc.cardemulation.HostEmulationManager")

            hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationActivated" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val target = currentValidTarget()
                    if (target != null) {
                        sessionIntercepted = true
                        ensureForwarder(target).prepareBind()
                    } else {
                        sessionIntercepted = false
                    }
                    chain.proceed()
                }
            }

            hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationData" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == ByteArray::class.java
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val target = currentValidTarget() ?: return@intercept chain.proceed()
                    val apdu = chain.getArg(0) as? ByteArray ?: return@intercept chain.proceed()
                    sessionIntercepted = true
                    ensureForwarder(target).forwardApdu(apdu)
                    null
                }
            }

            hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationDeactivated" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (sessionIntercepted) {
                        forwarder?.onDeactivated()
                        sessionIntercepted = false
                    }
                    chain.proceed()
                }
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed HostEmulationManager hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook HostEmulationManager", t)
        }
    }

    private fun captureNfcService(instance: Any?, args: List<Any?>) {
        if (instance != null) {
            nfcServiceInstance = instance
        }
        val ctx = args.firstOrNull { it is Context } as? Context
            ?: instance?.let { ReflectUtils.getField(it, "mContext") as? Context }
        if (ctx != null) {
            nfcContext = ctx
            registerReceiverIfNeeded(ctx)
        }
    }

    private fun registerReceiverIfNeeded(context: Context) {
        if (!receiverRegistered.compareAndSet(false, true)) return
        try {
            val filter = IntentFilter(SharedConstants.ACTION_SET_ACTIVE_HCE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(activeHceReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(activeHceReceiver, filter)
            }
        } catch (t: Throwable) {
            receiverRegistered.set(false)
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to register receiver", t)
        }
    }

    private fun currentValidTarget(): ActiveHceTarget? {
        val t = activeTarget ?: return null
        if (t.isExpired()) {
            clearActiveTarget("ttl_expired")
            return null
        }
        return t
    }

    private fun clearActiveTarget(reason: String) {
        expiryHandler.removeCallbacks(expiryRunnable)
        if (activeTarget != null) {
            module.log(Log.INFO, MiPayHceModule.TAG, "Cleared active HCE target ($reason)")
        }
        activeTarget = null
        sessionIntercepted = false
        forwarder?.unbind()
        forwarder = null

        if (routingHijacked.compareAndSet(true, false)) {
            routingController.reapplyNfccRouting(
                nfcServiceProvider = { nfcServiceInstance },
                activeTargetProvider = { activeTarget },
                reason = "restore:$reason"
            )
        }
    }

    private fun ensureForwarder(target: ActiveHceTarget): HceApduForwarder {
        val existing = forwarder
        if (existing != null && existing.matches(target)) {
            return existing
        }
        existing?.unbind()
        val ctx = nfcContext ?: throw IllegalStateException("NfcService context not yet captured")
        return HceApduForwarder(module, ctx, target, ::sendResponseToNfcc).also { forwarder = it }
    }

    private fun sendResponseToNfcc(data: ByteArray) {
        val svc = nfcServiceInstance ?: return
        val method = sendDataMethod ?: return
        try {
            method.invoke(svc, data)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "NfcService.sendData failed", t)
        }
    }
}
