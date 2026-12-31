package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet

import android.content.Context
import android.os.Bundle
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Constructor

internal class HyperOsCardManagerHook(private val module: XposedModule) {

    private var baseResponseCtor: Constructor<*>? = null

    fun install(classLoader: ClassLoader, listener: WalletEventListener) {
        resolveBaseResponseConstructor(classLoader)

        hookHasCard(classLoader, listener)
        hookGetAll(classLoader, listener)
        hookCardInfoGetAids(classLoader, listener)
        hookEditorPutGuards(classLoader, listener)
        hookManagerPutGuards(classLoader, listener)
        hookWriteAndCloudOperations(classLoader, listener)
    }

    private fun resolveBaseResponseConstructor(classLoader: ClassLoader) {
        try {
            val managerClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")
            val probeSignatures = listOf(
                "updateCards" to arrayOf(cardInfoClass),
                "updateCards" to arrayOf(cardInfoClass, Bundle::class.java),
                "deleteCard" to arrayOf(cardInfoClass, Bundle::class.java),
                "update" to arrayOf(cardInfoClass, Bundle::class.java),
                "issue" to arrayOf(cardInfoClass, Bundle::class.java)
            )
            var responseClass: Class<*>? = null
            for ((name, params) in probeSignatures) {
                val ret = try {
                    managerClass.getDeclaredMethod(name, *params).returnType
                } catch (_: NoSuchMethodException) {
                    null
                }
                if (ret != null && ret != Void.TYPE && !ret.isPrimitive && ret != Any::class.java) {
                    responseClass = ret
                    break
                }
            }
            if (responseClass == null) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to infer BaseResponse type from CardInfoManager")
                return
            }
            baseResponseCtor = responseClass.getDeclaredConstructor(
                Int::class.javaPrimitiveType,
                Array<Any>::class.java
            ).apply { isAccessible = true }
            module.log(Log.INFO, MiPayHceModule.TAG, "Resolved BaseResponse dynamically: ${responseClass.name}")
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to resolve BaseResponse(int, Object[])", t)
        }
    }

    private fun hookHasCard(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val method = cls.getDeclaredMethod("hasCard")
            module.hook(method).intercept { chain ->
                if (listener.hasVirtualCards()) {
                    return@intercept true
                }
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook CardInfoManager.hasCard", t)
        }
    }

    private fun hookGetAll(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val cacheLauncherClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager\$CacheLauncher")
            val method = cls.getDeclaredMethod("getAll", cacheLauncherClass)
            module.hook(method).intercept { chain ->
                val rawResult = chain.proceed()
                @Suppress("UNCHECKED_CAST")
                val result = rawResult as? MutableList<Any?> ?: return@intercept rawResult

                val ctx = ReflectUtils.getField(chain.thisObject, "mContext") as? Context
                if (ctx != null) {
                    listener.onWalletContextReady(ctx)
                }

                val injectedCards = listener.getInjectedCards(ctx)
                if (injectedCards.isEmpty()) {
                    return@intercept result
                }

                val existingAids = HashSet<String>()
                for (item in result) {
                    val aid = item?.let { ReflectUtils.getField(it, "mAid") as? String }
                    if (aid != null) existingAids.add(aid)
                }

                val merged = ArrayList<Any?>(result.size + injectedCards.size)
                merged.addAll(result)

                for (descriptor in injectedCards) {
                    if (existingAids.add(descriptor.cardId)) {
                        HyperOsSyntheticCardFactory.create(module, classLoader, descriptor)
                            ?.let { merged.add(it) }
                    }
                }
                merged
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed CardInfoManager.getAll read-only injection")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook CardInfoManager.getAll", t)
        }
    }

    private fun hookCardInfoGetAids(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")
            val getAidsMethod = cardInfoClass.getDeclaredMethod("getAids")
            module.hook(getAidsMethod).intercept { chain ->
                val cardInfo = chain.thisObject ?: return@intercept chain.proceed()
                val mAid = ReflectUtils.getField(cardInfo, "mAid") as? String
                if (mAid == null || !listener.isVirtualCard(mAid)) {
                    return@intercept chain.proceed()
                }
                val realAids = listener.getRealAids(mAid)
                    .map { it.trim().uppercase().trimEnd('*', '#') }
                    .filter { it.isNotEmpty() }
                    .distinct()
                if (realAids.isNotEmpty()) {
                    ArrayList(realAids)
                } else {
                    arrayListOf(mAid)
                }
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed CardInfo.getAids hook for smart select matching")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook CardInfo.getAids", t)
        }
    }

    private fun hookEditorPutGuards(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val editorClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager\$Editor")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")

            editorClass.declaredMethods.firstOrNull {
                it.name == "put" && it.parameterTypes.size == 1 && it.parameterTypes[0] == cardInfoClass
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (isSyntheticCardInfo(chain.getArg(0), listener)) {
                        return@intercept chain.thisObject
                    }
                    chain.proceed()
                }
            }

            editorClass.declaredMethods.firstOrNull {
                it.name == "put" && it.parameterTypes.size == 1 && it.parameterTypes[0] == List::class.java
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val list = chain.getArg(0) as? List<*> ?: return@intercept chain.proceed()
                    val filtered = list.filterNot { isSyntheticCardInfo(it, listener) }
                    if (filtered.size == list.size) {
                        return@intercept chain.proceed()
                    }
                    if (filtered.isEmpty()) {
                        return@intercept chain.thisObject
                    }
                    chain.proceed(arrayOf<Any?>(filtered))
                }
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed CardInfoManager\$Editor write barriers")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook CardInfoManager\$Editor.put", t)
        }
    }

    private fun hookManagerPutGuards(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")

            cls.declaredMethods.firstOrNull {
                it.name == "put" && it.parameterTypes.size == 1 && it.parameterTypes[0] == cardInfoClass
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (isSyntheticCardInfo(chain.getArg(0), listener)) {
                        return@intercept null
                    }
                    chain.proceed()
                }
            }

            cls.declaredMethods.firstOrNull {
                it.name == "put" && it.parameterTypes.size == 1 && it.parameterTypes[0] == List::class.java
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val list = chain.getArg(0) as? List<*> ?: return@intercept chain.proceed()
                    val filtered = list.filterNot { isSyntheticCardInfo(it, listener) }
                    if (filtered.size == list.size) {
                        return@intercept chain.proceed()
                    }
                    if (filtered.isEmpty()) {
                        return@intercept null
                    }
                    chain.proceed(arrayOf<Any?>(filtered))
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook CardInfoManager.put guards", t)
        }
    }

    private fun hookWriteAndCloudOperations(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")

            val guardedSignatures: List<Pair<String, Array<Class<*>>>> = listOf(
                "updateCards" to arrayOf(cardInfoClass, Bundle::class.java),
                "updateCards" to arrayOf(cardInfoClass),
                "update" to arrayOf(cardInfoClass, Bundle::class.java),
                "deleteCard" to arrayOf(cardInfoClass, Bundle::class.java),
                "processCard" to arrayOf(cardInfoClass),
                "issue" to arrayOf(cardInfoClass, Bundle::class.java),
                "transferOut" to arrayOf(cardInfoClass, Bundle::class.java),
                "returnCard" to arrayOf(cardInfoClass, Bundle::class.java)
            )

            for ((name, params) in guardedSignatures) {
                val method = try {
                    cls.getDeclaredMethod(name, *params)
                } catch (_: NoSuchMethodException) {
                    continue
                }
                module.hook(method).intercept { chain ->
                    if (isSyntheticCardInfo(chain.getArg(0), listener)) {
                        module.log(
                            Log.INFO,
                            MiPayHceModule.TAG,
                            "Blocked CardInfoManager.$name on synthetic HCE card"
                        )
                        return@intercept createUnsupportedResponse()
                    }
                    chain.proceed()
                }
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed CardInfoManager cloud/SE operation barriers")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook CardInfoManager write/cloud methods", t)
        }
    }

    private fun isSyntheticCardInfo(obj: Any?, listener: WalletEventListener): Boolean {
        if (obj == null) return false
        val mAid = ReflectUtils.getField(obj, "mAid") as? String
        return listener.isVirtualCard(mAid)
    }

    private fun createUnsupportedResponse(): Any? {
        return try {
            baseResponseCtor?.newInstance(-2, emptyArray<Any>())
        } catch (_: Throwable) {
            null
        }
    }
}
