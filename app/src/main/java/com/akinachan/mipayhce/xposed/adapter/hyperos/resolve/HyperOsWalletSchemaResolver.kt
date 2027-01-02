package com.akinachan.mipayhce.xposed.adapter.hyperos.resolve

import android.content.Context
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_DAEMON_BINDER_CLASS
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsSchemaResolveSupport.K_SWITCH_FRAGMENT_CLASS
import com.akinachan.mipayhce.xposed.common.dexkit.DexKitLoader
import com.akinachan.mipayhce.xposed.common.dexkit.DexSymbolCache
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single-pass DexKit + structural reflection resolver for [HyperOsWalletSchema].
 *
 * Delegates per-domain scanning and hydration to focused resolver objects and caches
 * descriptors in [DexSymbolCache] keyed by APK fingerprint.
 */
internal class HyperOsWalletSchemaResolver(private val module: XposedModule) {

    private val cache = DexSymbolCache(
        cacheNamespace = CACHE_NAMESPACE,
        schemaVersion = SCHEMA_VERSION,
        packageName = SharedConstants.PKG_TSM_CLIENT,
        module = module,
        tag = MiPayHceModule.TAG
    )

    private val flushedToDisk = AtomicBoolean(false)

    @Volatile
    private var resolvedSchema: HyperOsWalletSchema? = null

    fun resolve(classLoader: ClassLoader, context: Context? = null): HyperOsWalletSchema {
        resolvedSchema?.let { return it }
        synchronized(this) {
            resolvedSchema?.let { return it }

            val startMs = System.currentTimeMillis()
            val apkPath = DexKitLoader.resolveApkPath(classLoader, context)
            val descriptors = cache.getOrResolve(
                apkPath = apkPath,
                context = context,
                validate = { map ->
                    map.containsKey(K_DAEMON_BINDER_CLASS) || map.containsKey(K_SWITCH_FRAGMENT_CLASS)
                }
            ) {
                scanWithDexKit(classLoader, apkPath, context)
            }

            if (descriptors == null) {
                module.log(
                    Log.ERROR,
                    MiPayHceModule.TAG,
                    "HyperOsWalletSchemaResolver: DexKit scan unavailable; falling back to structural reflection only"
                )
            }

            val schema = hydrateSchema(classLoader, descriptors.orEmpty())
            resolvedSchema = schema

            val elapsed = System.currentTimeMillis() - startMs
            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "HyperOsWalletSchema resolved in ${elapsed}ms " +
                    "(descriptors=${descriptors?.size ?: 0}, " +
                    "switchFragment=${schema.quickSwipe.switchCardFragmentClass?.name}, " +
                    "daemonBinder=${schema.daemon.daemonBinderClass?.name}, " +
                    "simpleSwipe=${schema.notification.simpleSwipeUtilClass?.name}, " +
                    "blur=${schema.quickSwipe.blurManagerClass?.name})"
            )
            return schema
        }
    }

    fun flushCacheToDisk(context: Context) {
        if (flushedToDisk.compareAndSet(false, true)) {
            cache.flushToDisk(context)
        }
    }

    private fun scanWithDexKit(
        classLoader: ClassLoader,
        apkPath: String?,
        context: Context?
    ): Map<String, String>? {
        val block: (DexKitBridge) -> Map<String, String> = { bridge ->
            val out = LinkedHashMap<String, String>(64)
            HyperOsDaemonResolver.scan(bridge, out, module)
            HyperOsOrphanResolver.scan(bridge, out, module)
            val switchFragment = HyperOsQuickSwipeResolver.scan(bridge, out, module)
            val simpleSwipeSubtitle = HyperOsHciNotificationResolver.scanNotification(bridge, out)
            HyperOsHciNotificationResolver.scanHci(bridge, switchFragment, simpleSwipeSubtitle, out)
            out
        }

        return if (!apkPath.isNullOrBlank()) {
            DexKitLoader.withBridge(apkPath, module, MiPayHceModule.TAG, block)
        } else {
            DexKitLoader.withBridge(classLoader, context, module, MiPayHceModule.TAG, block = block)
        }
    }

    private fun hydrateSchema(
        classLoader: ClassLoader,
        map: Map<String, String>
    ): HyperOsWalletSchema = HyperOsWalletSchema(
        daemon = HyperOsDaemonResolver.hydrate(classLoader, map),
        orphan = HyperOsOrphanResolver.hydrate(classLoader, map),
        quickSwipe = HyperOsQuickSwipeResolver.hydrate(classLoader, map),
        notification = HyperOsHciNotificationResolver.hydrateNotification(classLoader, map),
        hci = HyperOsHciNotificationResolver.hydrateHci(classLoader, map)
    )

    companion object {
        private const val CACHE_NAMESPACE = "hyperos_wallet"
        private const val SCHEMA_VERSION = 2
    }
}
