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
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Modifier

class TsmClientHook(private val module: XposedModule) {

    @Volatile
    private var cachedCards: List<InjectedHceCard> = emptyList()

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

    private fun shouldRequireFingerprint(context: Context?, card: InjectedHceCard): Boolean {
        if (card.serviceKey in forcedFpServices) return true
        if (!requireFpWhenLocked || !card.requireDeviceUnlock) return false
        val km = context?.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return km.isKeyguardLocked && km.isKeyguardSecure
    }

    private fun getEnabledCards(): List<InjectedHceCard> = cachedCards.filter { it.enabled }

    private fun findCardByAid(aid: String?): InjectedHceCard? {
        if (aid == null || !aid.startsWith(SharedConstants.AID_PREFIX)) return null
        val id = aid.removePrefix(SharedConstants.AID_PREFIX)
        return cachedCards.firstOrNull { it.id == id }
    }

    private fun createSyntheticCardInfo(context: Context?, classLoader: ClassLoader, card: InjectedHceCard): Any? {
        return try {
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")
            val ctor = cardInfoClass.getDeclaredConstructor(String::class.java).apply { isAccessible = true }
            val instance = ctor.newInstance(SharedConstants.SYNTHETIC_CARD_TYPE)

            ReflectUtils.setField(instance, "mAid", card.syntheticAid)
            ReflectUtils.setField(instance, "mCardName", card.cardName)
            ReflectUtils.setField(instance, "mHasIssue", true)
            ReflectUtils.setField(instance, "mCardType", SharedConstants.SYNTHETIC_CARD_TYPE)
            ReflectUtils.setField(instance, "mIsSecure", shouldRequireFingerprint(context, card))

            val uiInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardUIInfo")
            val uiInfo = uiInfoClass.getDeclaredConstructor().newInstance()
            ReflectUtils.setField(instance, "mCardUIInfo", uiInfo)

            instance
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to create synthetic CardInfo for ${card.cardName}", t)
            null
        }
    }

    private fun hookCardInfoManagerHasCard(classLoader: ClassLoader) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val method = cls.getDeclaredMethod("hasCard")
            module.hook(method).intercept { chain ->
                if (getEnabledCards().isNotEmpty()) return@intercept true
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
                val enabled = getEnabledCards()
                if (enabled.isEmpty()) return@intercept chain.proceed()

                val args = chain.args.toTypedArray()
                val ctx = args[0] as? Context
                val originalList = args[1] as? List<*> ?: emptyList<Any>()
                val merged = ArrayList<Any?>(originalList.size + enabled.size)
                val existingAids = HashSet<String>()
                for (item in originalList) {
                    if (item != null) {
                        merged.add(item)
                        val aid = ReflectUtils.getField(item, "mAid") as? String
                        if (aid != null) existingAids.add(aid)
                    }
                }
                for (card in enabled) {
                    if (card.syntheticAid !in existingAids) {
                        createSyntheticCardInfo(ctx, classLoader, card)?.let { merged.add(it) }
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
                val enabled = getEnabledCards()
                if (enabled.isEmpty()) return@intercept chain.proceed()

                val modelObj = chain.thisObject ?: return@intercept chain.proceed()
                val ctx = try {
                    getContextMethod?.apply { isAccessible = true }?.invoke(modelObj) as? Context
                } catch (_: Throwable) {
                    null
                } ?: return@intercept chain.proceed()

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
                val injectedCard = findCardByAid(aid) ?: return@intercept chain.proceed()
                val view = chain.thisObject as? View ?: return@intercept chain.proceed()
                renderInjectedSlideView(view, injectedCard)
                null
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook SlideView", t)
        }
    }

    private fun renderInjectedSlideView(view: View, card: InjectedHceCard) {
        val ctx = view.context
        val res = ctx.resources
        val pkg = ctx.packageName

        fun findByName(name: String): View? {
            val id = res.getIdentifier(name, "id", pkg)
            return if (id != 0) view.findViewById(id) else null
        }

        val bitmap = loadCoverBitmap(card)
        view.background = RoundedBitmapDrawableFactory.create(res, bitmap).apply {
            cornerRadius = res.displayMetrics.density * 14f
            setAntiAlias(true)
        }
        view.foreground = null

        findByName("card_title_group")?.visibility = View.VISIBLE
        val titleView = (findByName("card_title") as? TextView)
            ?: (ReflectUtils.getField(view, "f14998m") as? TextView)
        titleView?.apply {
            text = card.cardName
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
                val injectedCard = findCardByAid(aid) ?: return@intercept chain.proceed()

                val needFp = shouldRequireFingerprint(getFragmentContext(fragmentObj), injectedCard)
                ReflectUtils.setField(cardInfo, "mIsSecure", needFp)
                needFp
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
                    if (context != null) sendActiveHceBroadcast(context, injectedCard)
                    postEnablePayEvent(classLoader, injectedCard.syntheticAid)
                    return@intercept null
                }

                if (context != null) sendClearHceBroadcast(context)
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
                (ReflectUtils.getField(chain.thisObject, "mContext") as? Context)?.let(::sendClearHceBroadcast)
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
                        (chain.thisObject as? Activity)?.let(::sendClearHceBroadcast)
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
}
