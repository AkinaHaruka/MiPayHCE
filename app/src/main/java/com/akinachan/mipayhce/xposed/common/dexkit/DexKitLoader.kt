package com.akinachan.mipayhce.xposed.common.dexkit

import android.content.Context
import android.util.Log
import dalvik.system.BaseDexClassLoader
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import java.io.File

/**
 * Generic, vendor-agnostic loader and lifecycle wrapper for DexKit.
 *
 * Handles safe native library loading (`libdexkit.so`), target APK path resolution from a
 * [ClassLoader] or [Context], and guaranteed [DexKitBridge.close] cleanup.
 */
object DexKitLoader {

    const val DEFAULT_TAG: String = "MiPayHCE-DexKit"

    private val loadLock = Any()

    @Volatile
    private var loadAttempted: Boolean = false

    @Volatile
    private var libraryLoaded: Boolean = false

    @Volatile
    private var loadFailure: Throwable? = null

    private val PATH_FROM_TO_STRING_REGEX = Regex("""(?:zip|dex) file "([^"]+)"""")

    /**
     * Ensures `libdexkit.so` is loaded once per process.
     *
     * @return `true` if DexKit native library is available for use.
     */
    fun ensureLoaded(module: XposedModule? = null, tag: String = DEFAULT_TAG): Boolean {
        if (libraryLoaded) return true
        synchronized(loadLock) {
            if (libraryLoaded) return true
            if (!loadAttempted) {
                loadAttempted = true
                try {
                    System.loadLibrary("dexkit")
                    libraryLoaded = true
                } catch (t: Throwable) {
                    loadFailure = t
                    module?.log(Log.ERROR, tag, "Failed to load native library 'dexkit'", t)
                }
            } else {
                loadFailure?.let { failure ->
                    module?.log(Log.WARN, tag, "Native library 'dexkit' previously failed to load", failure)
                }
            }
            return libraryLoaded
        }
    }

    /**
     * Resolves the primary APK/DEX file path backing [classLoader], falling back to
     * [Context.getApplicationInfo] `sourceDir` if needed.
     */
    fun resolveApkPath(classLoader: ClassLoader, context: Context? = null): String? {
        val candidates = resolveApkPaths(classLoader, context)
        if (candidates.isEmpty()) return null
        return candidates.firstOrNull { path ->
            path.endsWith(".apk", ignoreCase = true) && !isFrameworkPath(path)
        } ?: candidates.firstOrNull { path ->
            path.endsWith(".apk", ignoreCase = true)
        } ?: candidates.first()
    }

    /**
     * Resolves all existing APK/DEX file paths discovered from [classLoader] (`BaseDexClassLoader`
     * `pathList.dexElements` + string representation fallback) and [context].
     */
    fun resolveApkPaths(classLoader: ClassLoader, context: Context? = null): List<String> {
        val discovered = LinkedHashSet<String>()

        var current: ClassLoader? = classLoader
        while (current != null) {
            if (current is BaseDexClassLoader) {
                collectFromBaseDexClassLoader(current, discovered)
                collectFromClassLoaderString(current, discovered)
            }
            current = current.parent
        }

        context?.applicationInfo?.let { appInfo ->
            addIfExistingFile(appInfo.sourceDir, discovered)
            appInfo.splitSourceDirs?.forEach { splitPath ->
                addIfExistingFile(splitPath, discovered)
            }
        }

        return discovered.toList()
    }

    /**
     * Opens a [DexKitBridge] for [apkPath], runs [block], and guarantees the bridge is closed.
     *
     * Returns `null` if native loading fails, [apkPath] is invalid, or [block] throws.
     */
    fun <T> withBridge(
        apkPath: String,
        module: XposedModule? = null,
        tag: String = DEFAULT_TAG,
        block: (DexKitBridge) -> T
    ): T? {
        if (!ensureLoaded(module, tag)) return null
        if (apkPath.isBlank()) {
            module?.log(Log.WARN, tag, "Cannot create DexKitBridge: apkPath is blank")
            return null
        }
        return try {
            DexKitBridge.create(apkPath).use(block)
        } catch (t: Throwable) {
            module?.log(Log.ERROR, tag, "DexKit bridge execution failed for apkPath=$apkPath", t)
            null
        }
    }

    /**
     * Resolves the APK path from [classLoader] / [context] and runs [block] with a [DexKitBridge].
     *
     * If no APK path can be extracted on disk, falls back to
     * `DexKitBridge.create(classLoader, useMemoryDexFile)`.
     */
    fun <T> withBridge(
        classLoader: ClassLoader,
        context: Context? = null,
        module: XposedModule? = null,
        tag: String = DEFAULT_TAG,
        useMemoryDexFile: Boolean = false,
        block: (DexKitBridge) -> T
    ): T? {
        if (!ensureLoaded(module, tag)) return null
        val apkPath = resolveApkPath(classLoader, context)
        if (!apkPath.isNullOrBlank()) {
            return withBridge(apkPath, module, tag, block)
        }
        module?.log(
            Log.WARN,
            tag,
            "APK path unavailable from ClassLoader; falling back to DexKitBridge.create(classLoader, $useMemoryDexFile)"
        )
        return try {
            DexKitBridge.create(classLoader, useMemoryDexFile).use(block)
        } catch (t: Throwable) {
            module?.log(Log.ERROR, tag, "DexKit bridge execution failed for ClassLoader fallback", t)
            null
        }
    }

    private fun collectFromBaseDexClassLoader(
        classLoader: BaseDexClassLoader,
        out: MutableSet<String>
    ) {
        val pathList = ReflectionMatcher.findFieldByName(BaseDexClassLoader::class.java, "pathList")
            ?.let { ReflectionMatcher.getFieldValue(classLoader, it) }
            ?: return

        val dexElements = ReflectionMatcher.findFieldByName(pathList.javaClass, "dexElements")
            ?.let { ReflectionMatcher.getFieldValue(pathList, it) as? Array<*> }
            ?: return

        for (element in dexElements) {
            if (element == null) continue
            val elemClass = element.javaClass

            for (fieldName in ELEMENT_FILE_FIELDS) {
                val value = ReflectionMatcher.findFieldByName(elemClass, fieldName)
                    ?.let { ReflectionMatcher.getFieldValue(element, it) }
                if (value is File) {
                    addIfExistingFile(value.absolutePath, out)
                } else if (value is String) {
                    addIfExistingFile(value, out)
                }
            }

            val dexFile = ReflectionMatcher.findFieldByName(elemClass, "dexFile")
                ?.let { ReflectionMatcher.getFieldValue(element, it) }
            if (dexFile != null) {
                val fileName = ReflectionMatcher.findFieldByName(dexFile.javaClass, "mFileName")
                    ?.let { ReflectionMatcher.getFieldValue(dexFile, it) as? String }
                    ?: ReflectionMatcher.findMethodByName(dexFile.javaClass, "getName")
                        ?.let { ReflectionMatcher.invokeMethod(dexFile, it) as? String }
                addIfExistingFile(fileName, out)
            }
        }
    }

    private fun collectFromClassLoaderString(
        classLoader: ClassLoader,
        out: MutableSet<String>
    ) {
        val text = try {
            classLoader.toString()
        } catch (_: Throwable) {
            return
        }
        PATH_FROM_TO_STRING_REGEX.findAll(text).forEach { match ->
            addIfExistingFile(match.groupValues.getOrNull(1), out)
        }
    }

    private fun addIfExistingFile(path: String?, out: MutableSet<String>) {
        if (path.isNullOrBlank()) return
        try {
            val file = File(path)
            if (file.isFile) {
                out.add(file.absolutePath)
            }
        } catch (_: Throwable) {
            // Ignore unreadable/invalid paths
        }
    }

    private fun isFrameworkPath(path: String): Boolean {
        return path.startsWith("/system/framework/") ||
            path.startsWith("/apex/") ||
            path.startsWith("/system_ext/framework/")
    }

    private val ELEMENT_FILE_FIELDS = listOf("path", "file", "zip")
}
