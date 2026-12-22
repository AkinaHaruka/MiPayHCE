package com.akinachan.mipayhce.xposed.tsm

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.View
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.enhance.ResolvedEnhancedCard
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Modifier

class TsmClientHook(private val module: XposedModule) {

    private val renderer = TsmSlideViewRenderer(module)
    private val cardStore = TsmCardStore(module) { renderer.evictAll() }
    private val notifier = TsmActivationNotifier(module)

    fun install(classLoader: ClassLoader) {
        cardStore.init()
        hookCardInfoManagerHasCard(classLoader)
        hookSwipingCardListConstructor(classLoader)
        hookSwitchCardModelEmptyFallback(classLoader)
        hookSlideViewRender(classLoader)
        hookCardRequiresFingerprint(classLoader)
        hookCardActivation(classLoader)
        hookDeactivationLifecycle(classLoader)
    }

    private fun createSyntheticCardInfo(context: Context?, classLoader: ClassLoader, card: InjectedHceCard): Any? {
        return createSyntheticCardInfoInternal(
            classLoader = classLoader,
            syntheticAid = card.syntheticAid,
            cardName = card.cardName,
            isSecure = cardStore.shouldRequireFingerprint(context, card)
        )
    }

    private fun createSyntheticCardInfoForEnhanced(classLoader: ClassLoader, resolved: ResolvedEnhancedCard): Any? {
        return createSyntheticCardInfoInternal(
            classLoader = classLoader,
            syntheticAid = resolved.syntheticAid,
            cardName = resolved.card.displayName,
            isSecure = cardStore.shouldRequireFingerprintForEnhanced(resolved)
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
                if (cardStore.getEnabledCards().isNotEmpty() ||
                    cardStore.getEnabledEnhancedServices().isNotEmpty()
                ) {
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
                cardStore.reloadCards()
                cardStore.reloadEnhancedServices()
                val args = chain.args.toTypedArray()
                val ctx = args[0] as? Context
                cardStore.refreshEnhancedCards(ctx)

                val enabled = cardStore.getEnabledCards()
                val enhancedCards = cardStore.getCachedEnhancedCards()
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
                cardStore.reloadCards()
                cardStore.reloadEnhancedServices()
                val modelObj = chain.thisObject ?: return@intercept chain.proceed()
                val ctx = try {
                    getContextMethod?.apply { isAccessible = true }?.invoke(modelObj) as? Context
                } catch (_: Throwable) {
                    null
                } ?: return@intercept chain.proceed()

                cardStore.refreshEnhancedCards(ctx)
                val enabled = cardStore.getEnabledCards()
                val enhancedCards = cardStore.getCachedEnhancedCards()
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

                val injectedCard = cardStore.findCardByAid(aid)
                if (injectedCard != null) {
                    renderer.renderInjectedSlideView(view, injectedCard)
                    return@intercept null
                }

                val enhancedCard = cardStore.findEnhancedCardByAid(aid)
                if (enhancedCard != null) {
                    renderer.renderEnhancedSlideView(view, enhancedCard)
                    return@intercept null
                }

                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook SlideView", t)
        }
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
                val injectedCard = cardStore.findCardByAid(aid)
                if (injectedCard != null) {
                    val needFp = cardStore.shouldRequireFingerprint(getFragmentContext(fragmentObj), injectedCard)
                    ReflectUtils.setField(cardInfo, "mIsSecure", needFp)
                    return@intercept needFp
                }

                val enhancedCard = cardStore.findEnhancedCardByAid(aid)
                if (enhancedCard != null) {
                    val needFp = cardStore.shouldRequireFingerprintForEnhanced(enhancedCard)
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

                val injectedCard = cardStore.findCardByAid(aid)
                if (injectedCard != null) {
                    notifier.activateStandardCard(context, classLoader, injectedCard)
                    return@intercept null
                }

                val enhancedCard = cardStore.findEnhancedCardByAid(aid)
                if (enhancedCard != null) {
                    notifier.activateEnhancedCard(context, classLoader, enhancedCard)
                    return@intercept null
                }

                notifier.deactivate(context)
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
                notifier.deactivate(ReflectUtils.getField(chain.thisObject, "mContext") as? Context)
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
                        notifier.deactivate(chain.thisObject as? Activity)
                        chain.proceed()
                    }
                } catch (_: NoSuchMethodException) {
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook DoubleClickActivity lifecycle", t)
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
