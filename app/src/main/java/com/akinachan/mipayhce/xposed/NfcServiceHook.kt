package com.akinachan.mipayhce.xposed

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.nfc.cardemulation.HostApduService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.UserHandle
import android.util.Log
import io.github.libxposed.api.XposedModule
import com.akinachan.mipayhce.data.SharedConstants
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.ArrayDeque
import java.util.HashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class NfcServiceHook(private val module: XposedModule) {

    data class ActiveHceTarget(
        val packageName: String,
        val serviceName: String,
        val cardId: String,
        val cardName: String,
        val aids: List<String>,
        val activatedAtMs: Long
    ) {
        fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean {
            return nowMs - activatedAtMs > SharedConstants.ACTIVE_TARGET_TTL_MS
        }
    }

    @Volatile
    private var nfcContext: Context? = null

    @Volatile
    private var nfcServiceInstance: Any? = null

    private var sendDataMethod: Method? = null
    private var isNfcEnabledMethod: Method? = null
    private var getNciVersionMethod: Method? = null
    private var computeRoutingParametersMethod: Method? = null
    private var commitRoutingMethod: Method? = null

    private var aidEntryCtor: Constructor<*>? = null

    @Volatile
    private var activeTarget: ActiveHceTarget? = null

    @Volatile
    private var forwarder: HceApduForwarder? = null

    @Volatile
    private var sessionIntercepted: Boolean = false

    private val receiverRegistered = AtomicBoolean(false)
    private val routingHijacked = AtomicBoolean(false)
    private val routingLock = Any()
    private val routingExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MiPayHCE-Routing").apply { isDaemon = true }
    }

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

            val target = ActiveHceTarget(
                packageName = pkg,
                serviceName = svc,
                cardId = cardId,
                cardName = cardName,
                aids = aids,
                activatedAtMs = System.currentTimeMillis()
            )
            activeTarget = target
            sessionIntercepted = false
            forwarder?.unbind()
            forwarder = null

            expiryHandler.removeCallbacks(expiryRunnable)
            expiryHandler.postDelayed(expiryRunnable, SharedConstants.ACTIVE_TARGET_TTL_MS)

            routingHijacked.set(true)
            module.log(Log.INFO, MiPayHceModule.TAG, "Active HCE target set: $cardName ($pkg/$svc), aids=${aids.size}")
            reapplyNfccRouting("activate:$cardName")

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

            isNfcEnabledMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "isNfcEnabled" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            getNciVersionMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "getNciVersion" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            computeRoutingParametersMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "computeRoutingParameters" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            commitRoutingMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "commitRouting" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            var hookedCount = 0
            for (ctor in nfcServiceClass.declaredConstructors) {
                module.hook(ctor).intercept { chain ->
                    val result = chain.proceed()
                    captureNfcService(chain.thisObject, chain.args)
                    result
                }
                hookedCount++
            }
            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "Hooked $hookedCount NfcService ctor(s); sendData=${sendDataMethod != null}, " +
                    "isNfcEnabled=${isNfcEnabledMethod != null}, compute=${computeRoutingParametersMethod != null}, " +
                    "commit=${commitRoutingMethod != null}"
            )

            // Hook getDefaultSeSetting() -> return 0 (ROUTE_HOST) while hijacked
            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "getDefaultSeSetting" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (currentValidTarget() != null) {
                        return@intercept ROUTE_HOST
                    }
                    chain.proceed()
                }
                module.log(Log.INFO, MiPayHceModule.TAG, "Hooked NfcService.getDefaultSeSetting")
            } ?: module.log(Log.WARN, MiPayHceModule.TAG, "NfcService.getDefaultSeSetting not found")

            // Hook GetDefaultRouteEntry() -> return 0x0011 (HOST, unlocked + lockscreen) while hijacked
            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "GetDefaultRouteEntry" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (currentValidTarget() != null) {
                        return@intercept HOST_DEFAULT_ROUTE_ENTRY
                    }
                    chain.proceed()
                }
                module.log(Log.INFO, MiPayHceModule.TAG, "Hooked NfcService.GetDefaultRouteEntry")
            } ?: module.log(Log.WARN, MiPayHceModule.TAG, "NfcService.GetDefaultRouteEntry not found")

            // Hook getConfiguredDefaultRouteEntry() -> return 0x0011 while hijacked (used by commitRouting empty AID route)
            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "getConfiguredDefaultRouteEntry" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (currentValidTarget() != null) {
                        return@intercept HOST_DEFAULT_ROUTE_ENTRY
                    }
                    chain.proceed()
                }
                module.log(Log.INFO, MiPayHceModule.TAG, "Hooked NfcService.getConfiguredDefaultRouteEntry")
            } ?: module.log(Log.WARN, MiPayHceModule.TAG, "NfcService.getConfiguredDefaultRouteEntry not found")

            // Hook computeAndSetRoutingParameters() -> match Xiaomi setDefaultWallet(0) for Tech + Protocol routes
            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "computeAndSetRoutingParameters" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (currentValidTarget() != null) {
                        applyHostProtocolAndTechRouting(chain.thisObject)
                        return@intercept null
                    }
                    chain.proceed()
                }
                module.log(Log.INFO, MiPayHceModule.TAG, "Hooked NfcService.computeAndSetRoutingParameters")
            } ?: module.log(Log.WARN, MiPayHceModule.TAG, "NfcService.computeAndSetRoutingParameters not found")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook NfcService", t)
        }
    }

    private fun applyHostProtocolAndTechRouting(nfcService: Any?) {
        val instance = nfcService ?: return
        try {
            val deviceHost = getField(instance, "mDeviceHost") ?: return
            val setRoutingEntry = deviceHost.javaClass.methods.firstOrNull { m ->
                m.name == "setRoutingEntry" &&
                    m.parameterTypes.size == 4 &&
                    m.parameterTypes.all { it == Int::class.javaPrimitiveType }
            } ?: return

            val nciVersion = try {
                (getNciVersionMethod?.invoke(instance) as? Int) ?: -1
            } catch (_: Throwable) {
                -1
            }
            if (nciVersion == 16) {
                setRoutingEntry.invoke(deviceHost, 2, 32, ROUTE_HOST, POWER_STATE_HOST_ALL)
                setRoutingEntry.invoke(deviceHost, 2, 4, ROUTE_HOST, 1)
            }
            // Type 2 = protocol route, Value 1 = ISO-DEP, Route = 0 (HOST), Power = 0x11 (unlocked + lockscreen)
            setRoutingEntry.invoke(deviceHost, 2, 1, ROUTE_HOST, POWER_STATE_HOST_ALL)
            // Type 1 = tech route, Value 7 = Tech A/B/F, Route = 0 (HOST), Power = 0x11 (matches setDefaultWallet(0))
            setRoutingEntry.invoke(deviceHost, 1, 7, ROUTE_HOST, POWER_STATE_HOST_ALL)
            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "Applied HOST Protocol(ISO-DEP) + Tech(A/B/F) routing (power=0x11, nci=$nciVersion)"
            )
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to apply HOST protocol/tech routing", t)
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
            }
            if (configureMethod == null) {
                module.log(Log.WARN, MiPayHceModule.TAG, "AidRoutingManager.configureRouting(HashMap, boolean) not found")
                return
            }

            module.hook(configureMethod).intercept { chain ->
                val target = currentValidTarget() ?: return@intercept chain.proceed()
                val manager = chain.thisObject ?: return@intercept chain.proceed()
                val originalMap = chain.getArg(0) as? HashMap<*, *> ?: return@intercept chain.proceed()

                val modifiedMap = HashMap<String, Any>()

                // Keep only on-host entries so off-host eSE/SIM AIDs cannot conflict or hijack routing
                for ((rawKey, rawValue) in originalMap) {
                    val aid = rawKey as? String ?: continue
                    val entry = rawValue ?: continue
                    val isOnHost = (getField(entry, "isOnHost") as? Boolean) == true
                    if (isOnHost) {
                        setField(entry, "route", ROUTE_HOST)
                        setField(entry, "power", POWER_STATE_HOST_ALL)
                        modifiedMap[aid] = entry
                    }
                }

                // Inject / override all target HCE AIDs to HOST with unlocked + lockscreen power state
                val ctor = aidEntryCtor
                if (ctor != null) {
                    for (rawAid in target.aids) {
                        val aid = rawAid.trim().uppercase()
                        if (aid.isEmpty()) continue
                        val entry = ctor.newInstance(manager)
                        setField(entry, "isOnHost", true)
                        setField(entry, "offHostSE", null)
                        setField(entry, "route", ROUTE_HOST)
                        setField(entry, "power", POWER_STATE_HOST_ALL)
                        val aidInfo = when {
                            aid.endsWith("*") -> AID_INFO_PREFIX
                            aid.endsWith("#") -> AID_INFO_SUBSET
                            else -> AID_INFO_EXACT
                        }
                        setField(entry, "aidInfo", aidInfo)
                        modifiedMap[aid] = entry
                    }
                }

                module.log(
                    Log.INFO,
                    MiPayHceModule.TAG,
                    "AidRoutingManager.configureRouting hijacked: hostEntries=${modifiedMap.size}, targetAids=${target.aids.size}"
                )
                chain.proceed(arrayOf<Any?>(modifiedMap, true))
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Hooked AidRoutingManager.configureRouting(HashMap, boolean)")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook AidRoutingManager", t)
        }
    }

    private fun reapplyNfccRouting(reason: String) {
        routingExecutor.execute {
            synchronized(routingLock) {
                val instance = nfcServiceInstance ?: run {
                    module.log(Log.WARN, MiPayHceModule.TAG, "reapplyNfccRouting($reason) skipped: NfcService instance is null")
                    return@execute
                }
                val enabled = try {
                    (isNfcEnabledMethod?.invoke(instance) as? Boolean) ?: false
                } catch (_: Throwable) {
                    false
                }
                if (!enabled) {
                    module.log(Log.INFO, MiPayHceModule.TAG, "reapplyNfccRouting($reason) skipped: NFC disabled")
                    return@execute
                }

                module.log(Log.INFO, MiPayHceModule.TAG, "reapplyNfccRouting($reason): start")
                try {
                    val deviceHost = getField(instance, "mDeviceHost")
                    if (deviceHost != null) {
                        val clearEntry = deviceHost.javaClass.methods.firstOrNull { m ->
                            m.name == "clearRoutingEntry" &&
                                m.parameterTypes.size == 1 &&
                                m.parameterTypes[0] == Int::class.javaPrimitiveType
                        }
                        clearEntry?.invoke(deviceHost, 7)
                    } else {
                        module.log(Log.WARN, MiPayHceModule.TAG, "reapplyNfccRouting: mDeviceHost is null")
                    }

                    val aidRoutingManager = getField(instance, "mAidRoutingManager")
                    if (aidRoutingManager != null) {
                        aidRoutingManager.javaClass.methods.firstOrNull {
                            it.name == "onNfccRoutingTableCleared" && it.parameterTypes.isEmpty()
                        }?.invoke(aidRoutingManager)
                    } else {
                        module.log(Log.WARN, MiPayHceModule.TAG, "reapplyNfccRouting: mAidRoutingManager is null")
                    }

                    val cardEmulationManager = getField(instance, "mCardEmulationManager")
                    if (cardEmulationManager != null) {
                        cardEmulationManager.javaClass.methods.firstOrNull {
                            it.name == "onNfcEnabled" && it.parameterTypes.isEmpty()
                        }?.invoke(cardEmulationManager)
                    } else {
                        module.log(Log.WARN, MiPayHceModule.TAG, "reapplyNfccRouting: mCardEmulationManager is null")
                    }

                    computeRoutingParametersMethod?.invoke(instance)
                    if (reason.startsWith("activate:")) {
                        try {
                            val handler = getField(instance, "mHandler") as? Handler
                            // Msg 1001 = TECH AUTO RECOVERY -> setDiscoveryTech(3, 3847), matching setDefaultWallet(0)
                            handler?.sendEmptyMessage(MSG_TECH_AUTO_RECOVERY)
                        } catch (t: Throwable) {
                            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to send MSG_TECH_AUTO_RECOVERY", t)
                        }
                    }
                    commitRoutingMethod?.invoke(instance)
                    module.log(Log.INFO, MiPayHceModule.TAG, "reapplyNfccRouting($reason): done")
                } catch (t: Throwable) {
                    module.log(Log.ERROR, MiPayHceModule.TAG, "reapplyNfccRouting($reason) failed", t)
                }
            }
        }
    }

    private fun captureNfcService(instance: Any?, args: List<Any?>) {
        if (instance != null) {
            nfcServiceInstance = instance
        }
        val ctx = args.firstOrNull { it is Context } as? Context
            ?: instance?.let { getField(it, "mContext") as? Context }
        if (ctx != null) {
            nfcContext = ctx
            registerReceiverIfNeeded(ctx)
        }
    }

    private fun getField(target: Any, name: String): Any? {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                val f = cls.getDeclaredField(name)
                f.isAccessible = true
                return f.get(target)
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    private fun setField(target: Any, name: String, value: Any?) {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                val f = cls.getDeclaredField(name)
                f.isAccessible = true
                f.set(target, value)
                return
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to set field $name on ${target.javaClass.simpleName}", t)
                return
            }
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
            module.log(Log.INFO, MiPayHceModule.TAG, "Registered ACTIVE_HCE BroadcastReceiver")
        } catch (t: Throwable) {
            receiverRegistered.set(false)
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to register receiver", t)
        }
    }

    private fun hookHostEmulationManager(classLoader: ClassLoader) {
        try {
            val hemClass = classLoader.loadClass("com.android.nfc.cardemulation.HostEmulationManager")

            // onHostEmulationActivated()
            hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationActivated" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val target = currentValidTarget()
                    if (target != null) {
                        sessionIntercepted = true
                        ensureForwarder(target).prepareBind()
                        module.log(Log.INFO, MiPayHceModule.TAG, "HCE activated -> pre-binding ${target.packageName}/${target.serviceName}")
                    } else {
                        sessionIntercepted = false
                    }
                    chain.proceed()
                }
            }

            // onHostEmulationData(byte[])
            val dataMethod = hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationData" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == ByteArray::class.java
            }
            if (dataMethod != null) {
                module.hook(dataMethod).intercept { chain ->
                    val target = currentValidTarget() ?: return@intercept chain.proceed()
                    val apdu = chain.getArg(0) as? ByteArray ?: return@intercept chain.proceed()
                    sessionIntercepted = true
                    ensureForwarder(target).forwardApdu(apdu)
                    null
                }
                module.log(Log.INFO, MiPayHceModule.TAG, "Hooked HostEmulationManager.onHostEmulationData")
            } else {
                module.log(Log.WARN, MiPayHceModule.TAG, "HostEmulationManager.onHostEmulationData not found")
            }

            // onHostEmulationDeactivated()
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
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook HostEmulationManager", t)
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
            reapplyNfccRouting("restore:$reason")
        }
    }

    private fun ensureForwarder(target: ActiveHceTarget): HceApduForwarder {
        val existing = forwarder
        if (existing != null && existing.matches(target)) {
            return existing
        }
        existing?.unbind()
        val ctx = nfcContext ?: throw IllegalStateException("NfcService context not yet captured")
        return HceApduForwarder(ctx, target).also { forwarder = it }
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

    private inner class HceApduForwarder(
        private val context: Context,
        private val target: ActiveHceTarget
    ) {
        private val lock = Any()
        private val mainHandler = Handler(Looper.getMainLooper())
        private val pendingQueue = ArrayDeque<ByteArray>()
        private var serviceMessenger: Messenger? = null
        private var isBound = false
        private var isBinding = false

        private val replyMessenger = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                when (msg.what) {
                    MSG_RESPONSE_APDU -> {
                        val response = msg.data?.getByteArray("data")
                        if (response != null && response.isNotEmpty()) {
                            sendResponseToNfcc(response)
                        }
                    }

                    MSG_UNHANDLED -> {
                        sendResponseToNfcc(SW_UNKNOWN_ERROR)
                    }
                }
            }
        })

        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val messenger = service?.let { Messenger(it) }
                val queued: List<ByteArray>
                synchronized(lock) {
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
                target.cardId == other.cardId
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
                    if (!isBinding) {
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
                messenger = serviceMessenger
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
                sendResponseToNfcc(SW_UNKNOWN_ERROR)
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
                sendResponseToNfcc(SW_UNKNOWN_ERROR)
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
    }

    companion object {
        private const val ROUTE_HOST = 0
        private const val POWER_STATE_HOST_ALL = 0x11 // screen-on unlocked (0x01) | screen-on locked (0x10)
        private const val HOST_DEFAULT_ROUTE_ENTRY = (ROUTE_HOST shl 8) or POWER_STATE_HOST_ALL

        private const val AID_INFO_EXACT = 0x00
        private const val AID_INFO_PREFIX = 0x10
        private const val AID_INFO_SUBSET = 0x20

        private const val MSG_COMMAND_APDU = 0
        private const val MSG_RESPONSE_APDU = 1
        private const val MSG_DEACTIVATED = 2
        private const val MSG_UNHANDLED = 3
        private const val MSG_TECH_AUTO_RECOVERY = 1001
        private val SW_UNKNOWN_ERROR = byteArrayOf(0x6F.toByte(), 0x00.toByte())
    }
}
