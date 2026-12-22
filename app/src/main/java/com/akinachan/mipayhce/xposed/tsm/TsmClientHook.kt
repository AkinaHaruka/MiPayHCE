package com.akinachan.mipayhce.xposed.tsm

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.enhance.EnhanceProtocol
import com.akinachan.mipayhce.enhance.EnhanceServiceClient
import com.akinachan.mipayhce.enhance.EnhancedHceServiceConfig
import com.akinachan.mipayhce.enhance.ResolvedEnhancedCard
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Modifier

class TsmClientHook(private val module: XposedModule) {

    @Volatile
    private var cachedCards: List<InjectedHceCard> = emptyList()

    @Volatile
    private var cachedEnhancedServices: List<EnhancedHceServiceConfig> = emptyList()

    @Volatile
    private var cachedEnhancedCards: List<ResolvedEnhancedCard> = emptyList()

    @Volatile
    private var activeEnhancedCard: ResolvedEnhancedCard? = null

    @Volatile
    private var lastEnhancedRefreshMs: Long = 0L

    @Volatile
    private var requireFpWhenLocked: Boolean = true

    @Volatile
    private var forcedFpServices: Set<String> = emptySet()

    private var remotePrefs: SharedPreferences? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val coverCache = object : LruCache<String, Bitmap>(16) {}

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            SharedConstants.KEY_CARDS_JSON -> {
                reloadCards()
                coverCache.evictAll()
            }

            SharedConstants.KEY_ENHANCED_SERVICES_JSON -> {
                reloadEnhancedServices()
                coverCache.evictAll()
                lastEnhancedRefreshMs = 0L
            }

            SharedConstants.KEY_REQUIRE_FP_WHEN_LOCKED,
            SharedConstants.KEY_FORCED_FP_SERVICES -> {
                reloadSettings()
            }
        }
    }

    fun install(classLoader: ClassLoader) {
        initRemotePrefs()
        hookCardInfoManagerHasCard(classLoader)
        hookSwipingCardListConstructor(classLoader)
        hookSwitchCardModelEmptyFallback(classLoader)
        hookSlideViewRender(classLoader)
        hookCardRequiresFingerprint(classLoader)
        hookCardActivation(classLoader)
        hookDeactivationLifecycle(classLoader)
    }

    private fun initRemotePrefs() {
        try {
            val prefs = module.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs = prefs
            prefs.registerOnSharedPreferenceChangeListener(prefsListener)
            reloadSettings()
            reloadCards()
            reloadEnhancedServices()
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to init remote preferences", t)
        }
    }

    private fun reloadSettings() {
        try {
            val prefs = remotePrefs
            requireFpWhenLocked = prefs?.getBoolean(SharedConstants.KEY_REQUIRE_FP_WHEN_LOCKED, true) ?: true
            val forcedRaw = prefs?.getString(SharedConstants.KEY_FORCED_FP_SERVICES, null)
            forcedFpServices = ReflectUtils.parseStringSetJson(forcedRaw)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to reload settings", t)
        }
    }

    private fun reloadCards() {
        try {
            val json = remotePrefs?.getString(SharedConstants.KEY_CARDS_JSON, null)
            cachedCards = InjectedHceCard.listFromJson(json)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to reload cards", t)
        }
    }

    private fun reloadEnhancedServices() {
        try {
            val json = remotePrefs?.getString(SharedConstants.KEY_ENHANCED_SERVICES_JSON, null)
            cachedEnhancedServices = EnhancedHceServiceConfig.listFromJson(json)
            val enabledKeys = getEnabledEnhancedServices().map { it.serviceKey }.toSet()
            cachedEnhancedCards = cachedEnhancedCards.filter { it.service.serviceKey in enabledKeys }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to reload enhanced services", t)
        }
    }

    private fun getEnabledEnhancedServices(): List<EnhancedHceServiceConfig> =
        cachedEnhancedServices.filter { it.enabled }

    private fun refreshEnhancedCards(context: Context?, force: Boolean = false) {
        if (context == null) return
        val enabledServices = getEnabledEnhancedServices()
        if (enabledServices.isEmpty()) {
            cachedEnhancedCards = emptyList()
            lastEnhancedRefreshMs = 0L
            return
        }
        val now = System.currentTimeMillis()
        if (!force && now - lastEnhancedRefreshMs < ENHANCED_REFRESH_DEBOUNCE_MS) {
            return
        }
        lastEnhancedRefreshMs = now

        val previousByService = cachedEnhancedCards.groupBy { it.service.serviceKey }
        val resolved = ArrayList<ResolvedEnhancedCard>()
        for (svc in enabledServices) {
            val version = EnhanceServiceClient.queryProtocolVersion(
                context = context,
                authority = svc.enhanceAuthority,
                serviceName = svc.serviceClassName
            )
            if (!EnhanceProtocol.isVersionCompatible(version)) {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "Enhanced service ${svc.serviceKey} unsupported or unavailable (version=$version)"
                )
                previousByService[svc.serviceKey]?.let { resolved.addAll(it) }
                continue
            }
            val cards = EnhanceServiceClient.queryCards(
                context = context,
                authority = svc.enhanceAuthority,
                serviceName = svc.serviceClassName
            )
            if (cards != null) {
                for (card in cards) {
                    resolved.add(ResolvedEnhancedCard(svc, card))
                }
            } else {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "Enhanced service ${svc.serviceKey} get_cards returned null; keeping previous cache"
                )
                previousByService[svc.serviceKey]?.let { resolved.addAll(it) }
            }
        }
        cachedEnhancedCards = resolved
    }

    private fun shouldRequireFingerprint(context: Context?, card: InjectedHceCard): Boolean {
        if (card.serviceKey in forcedFpServices) return true
        if (!requireFpWhenLocked || !card.requireDeviceUnlock) return false
        val km = context?.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return km.isKeyguardLocked && km.isKeyguardSecure
    }

    private fun shouldRequireFingerprintForEnhanced(card: ResolvedEnhancedCard): Boolean {
        if (card.service.serviceKey in forcedFpServices) return true
        return card.card.requiresBiometric
    }

    private fun getEnabledCards(): List<InjectedHceCard> = cachedCards.filter { it.enabled }

    private fun findCardByAid(aid: String?): InjectedHceCard? {
        if (aid == null ||
            !aid.startsWith(SharedConstants.AID_PREFIX) ||
            aid.startsWith(SharedConstants.ENHANCED_AID_PREFIX)
        ) {
            return null
        }
        val id = aid.removePrefix(SharedConstants.AID_PREFIX)
        return cachedCards.firstOrNull { it.id == id }
    }

    private fun findEnhancedCardByAid(aid: String?): ResolvedEnhancedCard? {
        if (aid == null || !aid.startsWith(SharedConstants.ENHANCED_AID_PREFIX)) return null
        return cachedEnhancedCards.firstOrNull { it.syntheticAid == aid }
    }

    private fun createSyntheticCardInfo(context: Context?, classLoader: ClassLoader, card: InjectedHceCard): Any? {
        return createSyntheticCardInfoInternal(
            classLoader = classLoader,
            syntheticAid = card.syntheticAid,
            cardName = card.cardName,
            isSecure = shouldRequireFingerprint(context, card)
        )
    }

    private fun createSyntheticCardInfoForEnhanced(classLoader: ClassLoader, resolved: ResolvedEnhancedCard): Any? {
        return createSyntheticCardInfoInternal(
            classLoader = classLoader,
            syntheticAid = resolved.syntheticAid,
            cardName = resolved.card.displayName,
            isSecure = shouldRequireFingerprintForEnhanced(resolved)
        )
    }

    private fun createSyntheticCardInfoInternal(
        classLoader: ClassLoader,
        syntheticAid: String,
        cardName: String,
        isSecure: Boolean
    ): Any? {
        return try {
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")
            val ctor = cardInfoClass.getDeclaredConstructor(String::class.java).apply { isAccessible = true }
            val instance = ctor.newInstance(SharedConstants.SYNTHETIC_CARD_TYPE)

            ReflectUtils.setField(instance, "mAid", syntheticAid)
            ReflectUtils.setField(instance, "mCardName", cardName)
            ReflectUtils.setField(instance, "mHasIssue", true)
            ReflectUtils.setField(instance, "mCardType", SharedConstants.SYNTHETIC_CARD_TYPE)
            ReflectUtils.setField(instance, "mIsSecure", isSecure)

            val uiInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardUIInfo")
            val uiInfo = uiInfoClass.getDeclaredConstructor().newInstance()
            ReflectUtils.setField(instance, "mCardUIInfo", uiInfo)

            instance
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to create synthetic CardInfo for $cardName", t)
            null
        }
    }

    private fun hookCardInfoManagerHasCard(classLoader: ClassLoader) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val method = cls.getDeclaredMethod("hasCard")
            module.hook(method).intercept { chain ->
                if (getEnabledCards().isNotEmpty() || getEnabledEnhancedServices().isNotEmpty()) {
                    return@intercept true
                }
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook CardInfoManager.hasCard", t)
        }
    }

    private fun hookSwipingCardListConstructor(classLoader: ClassLoader) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.entity.SwipingCardList")
            val ctor = cls.getDeclaredConstructor(Context::class.java, List::class.java)
            module.hook(ctor).intercept { chain ->
                reloadCards()
                reloadEnhancedServices()
                val args = chain.args.toTypedArray()
                val ctx = args[0] as? Context
                refreshEnhancedCards(ctx)

                val enabled = getEnabledCards()
                val enhancedCards = cachedEnhancedCards
                if (enabled.isEmpty() && enhancedCards.isEmpty()) return@intercept chain.proceed()

                val originalList = args[1] as? List<*> ?: emptyList<Any>()
                val merged = ArrayList<Any?>(originalList.size + enabled.size + enhancedCards.size)
                val existingAids = HashSet<String>()
                for (item in originalList) {
                    if (item != null) {
                        merged.add(item)
                        val aid = ReflectUtils.getField(item, "mAid") as? String
                        if (aid != null) existingAids.add(aid)
                    }
                }
                for (card in enabled) {
                    if (existingAids.add(card.syntheticAid)) {
                        createSyntheticCardInfo(ctx, classLoader, card)?.let { merged.add(it) }
                    }
                }
                for (resolved in enhancedCards) {
                    if (existingAids.add(resolved.syntheticAid)) {
                        createSyntheticCardInfoForEnhanced(classLoader, resolved)?.let { merged.add(it) }
                    }
                }
                args[1] = merged
                chain.proceed(args)
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook SwipingCardList ctor", t)
        }
    }

    private fun hookSwitchCardModelEmptyFallback(classLoader: ClassLoader) {
        try {
            val modelClass = classLoader.loadClass("com.miui.tsmclient.model.c1")
            val cacheLauncherClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager\$CacheLauncher")
            val swipingCardListClass = classLoader.loadClass("com.miui.tsmclient.entity.SwipingCardList")
            val targetMethod = modelClass.declaredMethods.firstOrNull { m ->
                m.parameterTypes.size == 1 && m.parameterTypes[0] == cacheLauncherClass
            } ?: return

            val baseModelClass = modelClass.superclass
            val getContextMethod = baseModelClass?.declaredMethods?.firstOrNull {
                it.name == "g" && it.parameterTypes.isEmpty() && Context::class.java.isAssignableFrom(it.returnType)
            }
            val notifyMethod = baseModelClass?.declaredMethods?.firstOrNull {
                it.name == "i" && it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType, Bundle::class.java))
            }

            module.hook(targetMethod).intercept { chain ->
                reloadCards()
                reloadEnhancedServices()
                val modelObj = chain.thisObject ?: return@intercept chain.proceed()
                val ctx = try {
                    getContextMethod?.apply { isAccessible = true }?.invoke(modelObj) as? Context
                } catch (_: Throwable) {
                    null
                } ?: return@intercept chain.proceed()

                refreshEnhancedCards(ctx)
                val enabled = getEnabledCards()
                val enhancedCards = cachedEnhancedCards
                if (enabled.isEmpty() && enhancedCards.isEmpty()) return@intercept chain.proceed()

                val cardInfoManagerClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
                val manager = cardInfoManagerClass.getDeclaredMethod("getInstance", Context::class.java).invoke(null, ctx)
                val allCards = cardInfoManagerClass.getDeclaredMethod("getAll", cacheLauncherClass)
                    .invoke(manager, chain.getArg(0)) as? List<*>

                if (allCards.isNullOrEmpty()) {
                    val swipingListCtor = swipingCardListClass.getDeclaredConstructor(Context::class.java, List::class.java)
                    val swipingList = swipingListCtor.newInstance(ctx, ArrayList<Any>())
                    val bundle = Bundle().apply {
                        putParcelable("switch_page_data", swipingList as android.os.Parcelable)
                    }
                    notifyMethod?.apply { isAccessible = true }?.invoke(modelObj, 1, bundle)
                    return@intercept null
                }

                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook SwitchCardModel fallback", t)
        }
    }

    private fun hookSlideViewRender(classLoader: ClassLoader) {
        try {
            val slideViewClass = classLoader.loadClass("com.miui.tsmclient.ui.widget.SlideView")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")
            val method = slideViewClass.declaredMethods.firstOrNull { m ->
                m.parameterTypes.size == 1 && m.parameterTypes[0] == cardInfoClass
            } ?: return

            module.hook(method).intercept { chain ->
                val cardInfo = chain.getArg(0)
                val aid = cardInfo?.let { ReflectUtils.getField(it, "mAid") as? String }
                val view = chain.thisObject as? View ?: return@intercept chain.proceed()

                val injectedCard = findCardByAid(aid)
                if (injectedCard != null) {
                    renderInjectedSlideView(view, injectedCard)
                    return@intercept null
                }

                val enhancedCard = findEnhancedCardByAid(aid)
                if (enhancedCard != null) {
                    renderEnhancedSlideView(view, enhancedCard)
                    return@intercept null
                }

                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook SlideView", t)
        }
    }

    private fun renderInjectedSlideView(view: View, card: InjectedHceCard) {
        renderSlideViewInternal(view, card.cardName, loadCoverBitmap(card))
    }

    private fun renderEnhancedSlideView(view: View, resolved: ResolvedEnhancedCard) {
        renderSlideViewInternal(view, resolved.card.displayName, loadEnhancedCoverBitmap(view.context, resolved))
    }

    private fun renderSlideViewInternal(view: View, cardName: String, bitmap: Bitmap) {
        val ctx = view.context
        val res = ctx.resources
        val pkg = ctx.packageName

        fun findByName(name: String): View? {
            val id = res.getIdentifier(name, "id", pkg)
            return if (id != 0) view.findViewById(id) else null
        }

        view.background = RoundedBitmapDrawableFactory.create(res, bitmap).apply {
            cornerRadius = res.displayMetrics.density * 14f
            setAntiAlias(true)
        }
        view.foreground = null

        findByName("card_title_group")?.visibility = View.VISIBLE
        val titleView = (findByName("card_title") as? TextView)
            ?: (ReflectUtils.getField(view, "f14998m") as? TextView)
        titleView?.apply {
            text = cardName
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 2f, Color.argb(140, 0, 0, 0))
            visibility = View.VISIBLE
        }

        val numView = (findByName("card_num") as? TextView)
            ?: (ReflectUtils.getField(view, "f15000o") as? TextView)
        numView?.visibility = View.GONE
        (findByName("card_num_right") as? TextView)?.visibility = View.GONE
        (findByName("card_model_name") as? TextView)?.visibility = View.GONE
        (findByName("card_logo") as? ImageView)?.visibility = View.GONE
    }

    private fun loadEnhancedCoverBitmap(context: Context, resolved: ResolvedEnhancedCard): Bitmap {
        val cacheKey = "enh_${resolved.syntheticAid}_${resolved.card.coverUri}_${resolved.effectiveAccentColor}"
        coverCache.get(cacheKey)?.let { if (!it.isRecycled) return it }

        val coverUri = resolved.card.coverUri
        if (!coverUri.isNullOrBlank()) {
            val decoded = EnhanceServiceClient.decodeCoverFromUri(context, coverUri)
            if (decoded != null) {
                coverCache.put(cacheKey, decoded)
                return decoded
            }
        }

        val fallback = createGradientCover(resolved.effectiveAccentColor)
        coverCache.put(cacheKey, fallback)
        return fallback
    }

    private fun loadCoverBitmap(card: InjectedHceCard): Bitmap {
        val cacheKey = "${card.id}_${card.coverFileName}_${card.accentColor}"
        coverCache.get(cacheKey)?.let { if (!it.isRecycled) return it }

        val fileName = card.coverFileName
        if (!fileName.isNullOrBlank()) {
            try {
                val pfd: ParcelFileDescriptor = module.openRemoteFile(fileName)
                val decoded = pfd.use { descriptor ->
                    ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
                        BitmapFactory.decodeStream(stream)
                    }
                }
                if (decoded != null) {
                    coverCache.put(cacheKey, decoded)
                    return decoded
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Could not load remote cover $fileName", t)
            }
        }

        val fallback = createGradientCover(card.accentColor)
        coverCache.put(cacheKey, fallback)
        return fallback
    }

    private fun createGradientCover(accentColor: Int): Bitmap {
        val w = SharedConstants.COVER_WIDTH
        val h = SharedConstants.COVER_HEIGHT
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val start = ColorUtils.blendARGB(accentColor, Color.WHITE, 0.14f)
        val end = ColorUtils.blendARGB(accentColor, Color.BLACK, 0.35f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), start, end, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        return bitmap
    }

    private fun hookCardRequiresFingerprint(classLoader: ClassLoader) {
        try {
            val fragmentClass = classLoader.loadClass("k7.n0")
            val method = try {
                fragmentClass.getDeclaredMethod("E7")
            } catch (_: NoSuchMethodException) {
                return
            }

            module.hook(method).intercept { chain ->
                val fragmentObj = chain.thisObject ?: return@intercept chain.proceed()
                val stackItem = ReflectUtils.getField(fragmentObj, "H0") ?: return@intercept chain.proceed()
                val cardInfo = try {
                    stackItem.javaClass.getDeclaredMethod("a").apply { isAccessible = true }.invoke(stackItem)
                } catch (_: Throwable) {
                    ReflectUtils.getField(stackItem, "f14164a")
                } ?: return@intercept chain.proceed()

                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                val injectedCard = findCardByAid(aid)
                if (injectedCard != null) {
                    val needFp = shouldRequireFingerprint(getFragmentContext(fragmentObj), injectedCard)
                    ReflectUtils.setField(cardInfo, "mIsSecure", needFp)
                    return@intercept needFp
                }

                val enhancedCard = findEnhancedCardByAid(aid)
                if (enhancedCard != null) {
                    val needFp = shouldRequireFingerprintForEnhanced(enhancedCard)
                    ReflectUtils.setField(cardInfo, "mIsSecure", needFp)
                    return@intercept needFp
                }

                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook SwitchCardFragment.E7()", t)
        }
    }

    private fun hookCardActivation(classLoader: ClassLoader) {
        try {
            val fragmentClass = classLoader.loadClass("k7.n0")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")
            val activateMethod = try {
                fragmentClass.getDeclaredMethod("Z6", cardInfoClass)
            } catch (_: NoSuchMethodException) {
                fragmentClass.declaredMethods.firstOrNull { m ->
                    Modifier.isPrivate(m.modifiers) &&
                        m.returnType == Void.TYPE &&
                        m.parameterTypes.size == 1 &&
                        m.parameterTypes[0] == cardInfoClass
                }
            } ?: return

            module.hook(activateMethod).intercept { chain ->
                val cardInfo = chain.getArg(0) ?: return@intercept chain.proceed()
                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                val context = getFragmentContext(chain.thisObject)
                val injectedCard = findCardByAid(aid)
                if (injectedCard != null) {
                    if (context != null) {
                        clearActiveEnhancedCard(context)
                        sendActiveHceBroadcast(context, injectedCard)
                    }
                    postEnablePayEvent(classLoader, injectedCard.syntheticAid)
                    return@intercept null
                }

                val enhancedCard = findEnhancedCardByAid(aid)
                if (enhancedCard != null) {
                    val prev = activeEnhancedCard
                    if (prev != null && prev.syntheticAid != enhancedCard.syntheticAid && context != null) {
                        notifyEnhancedDeselected(context, prev)
                    }
                    activeEnhancedCard = enhancedCard
                    if (context != null) {
                        EnhanceServiceClient.notifyCardSelectedAsync(
                            context = context,
                            authority = enhancedCard.service.enhanceAuthority,
                            serviceName = enhancedCard.service.serviceClassName,
                            cardId = enhancedCard.card.cardId
                        )
                        sendActiveEnhancedHceBroadcast(context, enhancedCard)
                    }
                    postEnablePayEvent(classLoader, enhancedCard.syntheticAid)
                    return@intercept null
                }

                if (context != null) {
                    clearActiveEnhancedCard(context)
                    sendClearHceBroadcast(context)
                }
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook card activation", t)
        }
    }

    private fun hookDeactivationLifecycle(classLoader: ClassLoader) {
        try {
            val adapterClass = classLoader.loadClass("com.miui.tsmclient.ui.quick.CardStackAdapter")
            module.hook(adapterClass.getDeclaredMethod("onCardsPoppedUp")).intercept { chain ->
                (ReflectUtils.getField(chain.thisObject, "mContext") as? Context)?.let { ctx ->
                    clearActiveEnhancedCard(ctx)
                    sendClearHceBroadcast(ctx)
                }
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook CardStackAdapter.onCardsPoppedUp", t)
        }

        try {
            val activityClass = classLoader.loadClass("com.miui.tsmclient.ui.quick.DoubleClickActivity")
            for (name in listOf("onPause", "onDestroy")) {
                try {
                    module.hook(activityClass.getDeclaredMethod(name)).intercept { chain ->
                        (chain.thisObject as? Activity)?.let { act ->
                            clearActiveEnhancedCard(act)
                            sendClearHceBroadcast(act)
                        }
                        chain.proceed()
                    }
                } catch (_: NoSuchMethodException) {
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook DoubleClickActivity lifecycle", t)
        }
    }

    private fun postEnablePayEvent(classLoader: ClassLoader, syntheticAid: String) {
        mainHandler.postDelayed({
            try {
                val eventClass = classLoader.loadClass("com.miui.tsmclient.entity.eventbus.ContactLessPayEvent")
                val operTypeClass = classLoader.loadClass("com.miui.tsmclient.entity.eventbus.ContactLessPayEvent\$PayOperType")
                val enablePayEnum = operTypeClass.enumConstants?.firstOrNull { (it as Enum<*>).name == "ENABLE_PAY" }
                    ?: return@postDelayed
                val event = eventClass.getDeclaredConstructor(operTypeClass, String::class.java, Int::class.javaPrimitiveType)
                    .newInstance(enablePayEnum, syntheticAid, 0)
                val eventBusClass = classLoader.loadClass("de.greenrobot.event.EventBus")
                val bus = eventBusClass.getDeclaredMethod("getDefault").invoke(null)
                eventBusClass.getDeclaredMethod("post", Any::class.java).invoke(bus, event)
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to post ContactLessPayEvent", t)
            }
        }, 50L)
    }

    private fun sendActiveHceBroadcast(context: Context, card: InjectedHceCard) {
        val baseIntent = Intent(SharedConstants.ACTION_SET_ACTIVE_HCE).apply {
            putExtra(SharedConstants.EXTRA_ACTIVE, true)
            putExtra(SharedConstants.EXTRA_PACKAGE_NAME, card.packageName)
            putExtra(SharedConstants.EXTRA_SERVICE_NAME, card.serviceClassName)
            putExtra(SharedConstants.EXTRA_CARD_ID, card.id)
            putExtra(SharedConstants.EXTRA_CARD_NAME, card.cardName)
            putStringArrayListExtra(SharedConstants.EXTRA_AIDS, ArrayList(card.aids))
            card.activeUidProfile?.uidHex?.let { uidHex ->
                putExtra(SharedConstants.EXTRA_CUSTOM_UID, uidHex)
            }
        }
        sendToNfcPackages(context, baseIntent)
    }

    private fun sendActiveEnhancedHceBroadcast(context: Context, resolved: ResolvedEnhancedCard) {
        val baseIntent = Intent(SharedConstants.ACTION_SET_ACTIVE_HCE).apply {
            putExtra(SharedConstants.EXTRA_ACTIVE, true)
            putExtra(SharedConstants.EXTRA_PACKAGE_NAME, resolved.service.packageName)
            putExtra(SharedConstants.EXTRA_SERVICE_NAME, resolved.service.serviceClassName)
            putExtra(SharedConstants.EXTRA_CARD_ID, resolved.card.cardId)
            putExtra(SharedConstants.EXTRA_CARD_NAME, resolved.card.displayName)
            putStringArrayListExtra(SharedConstants.EXTRA_AIDS, ArrayList(resolved.service.aids))
            resolved.card.normalizedUidHex?.let { uidHex ->
                putExtra(SharedConstants.EXTRA_CUSTOM_UID, uidHex)
            }
        }
        sendToNfcPackages(context, baseIntent)
    }

    private fun clearActiveEnhancedCard(context: Context) {
        val prev = activeEnhancedCard ?: return
        activeEnhancedCard = null
        notifyEnhancedDeselected(context, prev)
    }

    private fun notifyEnhancedDeselected(context: Context, resolved: ResolvedEnhancedCard) {
        EnhanceServiceClient.notifyCardDeselectedAsync(
            context = context,
            authority = resolved.service.enhanceAuthority,
            serviceName = resolved.service.serviceClassName,
            cardId = resolved.card.cardId
        )
    }

    private fun sendClearHceBroadcast(context: Context) {
        sendToNfcPackages(context, Intent(SharedConstants.ACTION_SET_ACTIVE_HCE).apply {
            putExtra(SharedConstants.EXTRA_ACTIVE, false)
        })
    }

    private fun sendToNfcPackages(context: Context, baseIntent: Intent) {
        for (pkg in listOf(SharedConstants.PKG_ANDROID_NFC, SharedConstants.PKG_GOOGLE_NFC)) {
            try {
                context.sendBroadcast(Intent(baseIntent).setPackage(pkg))
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Broadcast to $pkg failed", t)
            }
        }
    }

    private fun getFragmentContext(fragmentObj: Any?): Context? {
        if (fragmentObj == null) return null
        return try {
            fragmentObj.javaClass.methods.firstOrNull {
                it.name == "getContext" && it.parameterTypes.isEmpty()
            }?.invoke(fragmentObj) as? Context
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val ENHANCED_REFRESH_DEBOUNCE_MS = 1_500L
    }
}
