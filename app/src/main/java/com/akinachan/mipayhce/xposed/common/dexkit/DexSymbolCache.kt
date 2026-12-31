package com.akinachan.mipayhce.xposed.common.dexkit

import android.content.Context
import android.os.Process
import android.util.Log
import io.github.libxposed.api.XposedModule
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Fingerprint of a target APK/DEX file used to invalidate cached symbols automatically on updates.
 */
data class DexApkFingerprint(
    val apkPath: String,
    val fileSize: Long,
    val lastModified: Long
) {
    fun cacheKey(): String = "$apkPath|$fileSize|$lastModified"

    companion object {
        fun fromPath(apkPath: String?): DexApkFingerprint? {
            if (apkPath.isNullOrBlank()) return null
            return try {
                val file = File(apkPath)
                if (!file.isFile) return null
                DexApkFingerprint(
                    apkPath = file.absolutePath,
                    fileSize = file.length(),
                    lastModified = file.lastModified()
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}

/**
 * Parsed representation of a cached method descriptor.
 *
 * [paramDescriptors] is `null` when only `className#methodName` was stored without a JVM signature;
 * an empty list represents a zero-argument `()` method.
 */
data class DexMethodDescriptor(
    val className: String,
    val methodName: String,
    val paramDescriptors: List<String>?,
    val returnDescriptor: String?
) {
    fun toDescriptor(): String {
        return if (paramDescriptors != null && returnDescriptor != null) {
            "$className#$methodName(${paramDescriptors.joinToString("")})$returnDescriptor"
        } else {
            "$className#$methodName"
        }
    }
}

/**
 * Parsed representation of a cached field descriptor.
 */
data class DexFieldDescriptor(
    val className: String,
    val fieldName: String,
    val typeDescriptor: String?
) {
    fun toDescriptor(): String {
        return if (!typeDescriptor.isNullOrBlank()) {
            "$className#$fieldName:$typeDescriptor"
        } else {
            "$className#$fieldName"
        }
    }
}

/**
 * Lightweight persistent JSON cache for resolved DEX symbols (`Map<String, String>`).
 *
 * Cache entries are stored in the host app's `codeCacheDir` (falling back to an in-memory map
 * if no writable directory is available yet) and keyed by [cacheNamespace], [schemaVersion],
 * and the target APK fingerprint (`apkPath`, `file.length()`, `file.lastModified()`).
 */
class DexSymbolCache(
    val cacheNamespace: String,
    val schemaVersion: Int,
    private val packageName: String? = null,
    private val module: XposedModule? = null,
    private val tag: String = DexKitLoader.DEFAULT_TAG
) {

    /**
     * Loads cached symbols for [apkPath] if the namespace, schema version, and APK fingerprint match.
     *
     * Checks in-memory cache first, then disk (`codeCacheDir`). Returns `null` on miss or mismatch.
     */
    fun load(apkPath: String?, context: Context? = null): Map<String, String>? {
        val fingerprint = DexApkFingerprint.fromPath(apkPath)
        val memKey = memoryKey(fingerprint, apkPath)
        memoryCache[memKey]?.let { return it }

        if (fingerprint == null) return null
        val cacheFile = resolveCacheFile(context) ?: return null
        if (!cacheFile.isFile) return null

        val loaded = synchronized(diskLock) {
            readFromDiskLocked(cacheFile, fingerprint)
        } ?: return null

        memoryCache[memKey] = loaded
        return loaded
    }

    /**
     * Saves [symbols] to the in-memory cache and attempts to persist them to disk in `codeCacheDir`.
     *
     * @return `true` if persisted to disk, `false` if only cached in memory.
     */
    fun save(
        apkPath: String?,
        symbols: Map<String, String>,
        context: Context? = null
    ): Boolean {
        val snapshot = LinkedHashMap(symbols)
        val fingerprint = DexApkFingerprint.fromPath(apkPath)
        val memKey = memoryKey(fingerprint, apkPath)
        memoryCache[memKey] = snapshot
        latestNamespaceEntry[namespaceKey()] = PendingDiskEntry(fingerprint, snapshot)

        if (fingerprint == null) return false
        val cacheFile = resolveCacheFile(context) ?: return false

        return synchronized(diskLock) {
            writeToDiskLocked(cacheFile, fingerprint, snapshot)
        }
    }

    /**
     * Flushes the most recently saved in-memory symbol table for this namespace to disk once
     * a [Context] becomes available (useful when initial resolution ran during `onPackageReady`
     * before `Application` creation).
     */
    fun flushToDisk(context: Context): Boolean {
        val pending = latestNamespaceEntry[namespaceKey()] ?: return false
        val fingerprint = pending.fingerprint ?: return false
        val cacheFile = resolveCacheFile(context) ?: return false
        return synchronized(diskLock) {
            writeToDiskLocked(cacheFile, fingerprint, pending.symbols)
        }
    }

    /**
     * Returns cached symbols if present and accepted by [validate]; otherwise runs [resolver],
     * validates the result, caches it, and returns it.
     */
    fun getOrResolve(
        apkPath: String?,
        context: Context? = null,
        validate: (Map<String, String>) -> Boolean = { it.isNotEmpty() },
        resolver: () -> Map<String, String>?
    ): Map<String, String>? {
        val cached = load(apkPath, context)
        if (cached != null && validate(cached)) {
            return cached
        }
        val resolved = resolver() ?: return null
        if (!validate(resolved)) return null
        save(apkPath, resolved, context)
        return resolved
    }

    /**
     * Removes in-memory entries and deletes the on-disk cache file for this namespace.
     */
    fun clear(context: Context? = null) {
        val prefix = "${namespaceKey()}:"
        memoryCache.keys.removeIf { it.startsWith(prefix) }
        latestNamespaceEntry.remove(namespaceKey())
        val cacheFile = resolveCacheFile(context) ?: return
        synchronized(diskLock) {
            try {
                if (cacheFile.exists()) cacheFile.delete()
            } catch (_: Throwable) {
                // Ignore delete errors
            }
        }
    }

    private fun namespaceKey(): String = "$cacheNamespace#v$schemaVersion"

    private fun memoryKey(fingerprint: DexApkFingerprint?, rawApkPath: String?): String {
        val fpKey = fingerprint?.cacheKey() ?: rawApkPath.orEmpty()
        return "${namespaceKey()}:$fpKey"
    }

    private fun resolveCacheFile(context: Context?): File? {
        val dir = resolveCacheDir(context) ?: return null
        val safeNamespace = cacheNamespace.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(dir, "dexkit_cache_${safeNamespace}.json")
    }

    private fun resolveCacheDir(context: Context?): File? {
        val candidates = ArrayList<File?>(4)
        if (context != null) {
            candidates.add(runCatching { context.codeCacheDir }.getOrNull())
            candidates.add(runCatching { context.cacheDir }.getOrNull())
        }
        val appContext = tryResolveCurrentApplication()
        if (appContext != null) {
            candidates.add(runCatching { appContext.codeCacheDir }.getOrNull())
            candidates.add(runCatching { appContext.cacheDir }.getOrNull())
        }
        val pkg = packageName ?: context?.packageName ?: appContext?.packageName
        if (!pkg.isNullOrBlank()) {
            val userId = Process.myUid() / PER_USER_RANGE
            candidates.add(File("/data/user/$userId/$pkg/code_cache"))
            candidates.add(File("/data/user/$userId/$pkg/cache"))
        }

        for (dir in candidates) {
            if (dir == null) continue
            try {
                if (dir.isDirectory && dir.canWrite()) return dir
                if (!dir.exists() && dir.mkdirs() && dir.canWrite()) return dir
            } catch (_: Throwable) {
                // Try next candidate
            }
        }
        return null
    }

    private fun tryResolveCurrentApplication(): Context? {
        return try {
            val activityThread = Class.forName("android.app.ActivityThread")
            val currentApp = activityThread.getDeclaredMethod("currentApplication")
            currentApp.isAccessible = true
            currentApp.invoke(null) as? Context
        } catch (_: Throwable) {
            null
        }
    }

    private fun readFromDiskLocked(
        cacheFile: File,
        expectedFingerprint: DexApkFingerprint
    ): Map<String, String>? {
        return try {
            val content = cacheFile.readText(Charsets.UTF_8)
            if (content.isBlank()) return null
            val root = JSONObject(content)
            if (root.optString(KEY_NAMESPACE) != cacheNamespace) return null
            if (root.optInt(KEY_SCHEMA_VERSION, -1) != schemaVersion) return null
            if (root.optString(KEY_APK_PATH) != expectedFingerprint.apkPath) return null
            if (root.optLong(KEY_FILE_SIZE, -1L) != expectedFingerprint.fileSize) return null
            if (root.optLong(KEY_LAST_MODIFIED, -1L) != expectedFingerprint.lastModified) return null

            val symbolsObj = root.optJSONObject(KEY_SYMBOLS) ?: return null
            val result = LinkedHashMap<String, String>(symbolsObj.length())
            val keys = symbolsObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = symbolsObj.optString(key, "")
                if (value.isNotEmpty()) {
                    result[key] = value
                }
            }
            result
        } catch (t: Throwable) {
            module?.log(Log.WARN, tag, "Failed to read DexSymbolCache from ${cacheFile.absolutePath}", t)
            null
        }
    }

    private fun writeToDiskLocked(
        cacheFile: File,
        fingerprint: DexApkFingerprint,
        symbols: Map<String, String>
    ): Boolean {
        val tempFile = File(
            cacheFile.parentFile,
            "${cacheFile.name}.${Process.myPid()}.${tempFileCounter.incrementAndGet()}.${System.nanoTime()}.tmp"
        )
        return try {
            val symbolsObj = JSONObject()
            for ((k, v) in symbols) {
                symbolsObj.put(k, v)
            }
            val root = JSONObject().apply {
                put(KEY_NAMESPACE, cacheNamespace)
                put(KEY_SCHEMA_VERSION, schemaVersion)
                put(KEY_APK_PATH, fingerprint.apkPath)
                put(KEY_FILE_SIZE, fingerprint.fileSize)
                put(KEY_LAST_MODIFIED, fingerprint.lastModified)
                put(KEY_SYMBOLS, symbolsObj)
            }
            val payload = root.toString()
            tempFile.writeText(payload, Charsets.UTF_8)
            if (!tempFile.renameTo(cacheFile)) {
                cacheFile.writeText(payload, Charsets.UTF_8)
            }
            true
        } catch (t: Throwable) {
            module?.log(Log.WARN, tag, "Failed to persist DexSymbolCache to ${cacheFile.absolutePath}", t)
            false
        } finally {
            try {
                if (tempFile.exists()) tempFile.delete()
            } catch (_: Throwable) {
                // Ignore temp file cleanup errors
            }
        }
    }

    private data class PendingDiskEntry(
        val fingerprint: DexApkFingerprint?,
        val symbols: Map<String, String>
    )

    companion object {
        private const val KEY_NAMESPACE = "namespace"
        private const val KEY_SCHEMA_VERSION = "schemaVersion"
        private const val KEY_APK_PATH = "apkPath"
        private const val KEY_FILE_SIZE = "fileSize"
        private const val KEY_LAST_MODIFIED = "lastModified"
        private const val KEY_SYMBOLS = "symbols"
        private const val PER_USER_RANGE = 100_000

        private val diskLock = Any()
        private val tempFileCounter = AtomicLong(0L)
        private val memoryCache = ConcurrentHashMap<String, Map<String, String>>()
        private val latestNamespaceEntry = ConcurrentHashMap<String, PendingDiskEntry>()

        /**
         * Formats a method descriptor in `className#methodName(params)ret` format.
         *
         * [methodSign] should be a JVM descriptor such as `(Ljava/lang/String;I)V` (as returned by
         * DexKit `MethodData.methodSign` / `DexMethod.methodSign`), or `null` for name-only.
         */
        fun formatMethodDescriptor(
            className: String,
            methodName: String,
            methodSign: String? = null
        ): String {
            val normalizedClass = descriptorToClassName(className)
            return if (!methodSign.isNullOrBlank()) {
                "$normalizedClass#$methodName$methodSign"
            } else {
                "$normalizedClass#$methodName"
            }
        }

        /**
         * Formats a reflected [Method] into `className#methodName(params)ret` descriptor format.
         */
        fun formatMethodDescriptor(method: Method): String {
            val params = method.parameterTypes.joinToString("") { toJvmTypeDescriptor(it) }
            val ret = toJvmTypeDescriptor(method.returnType)
            return "${method.declaringClass.name}#${method.name}($params)$ret"
        }

        /**
         * Formats a reflected [Constructor] into `className#<init>(params)V` descriptor format.
         */
        fun formatConstructorDescriptor(constructor: Constructor<*>): String {
            val params = constructor.parameterTypes.joinToString("") { toJvmTypeDescriptor(it) }
            return "${constructor.declaringClass.name}#<init>($params)V"
        }

        /**
         * Formats a field descriptor in `className#fieldName` or `className#fieldName:typeSign` format.
         */
        fun formatFieldDescriptor(
            className: String,
            fieldName: String,
            typeSign: String? = null
        ): String {
            val normalizedClass = descriptorToClassName(className)
            return if (!typeSign.isNullOrBlank()) {
                "$normalizedClass#$fieldName:$typeSign"
            } else {
                "$normalizedClass#$fieldName"
            }
        }

        /**
         * Formats a reflected [Field] into `className#fieldName:typeDescriptor` format.
         */
        fun formatFieldDescriptor(field: Field): String {
            return "${field.declaringClass.name}#${field.name}:${toJvmTypeDescriptor(field.type)}"
        }

        /**
         * Parses a method descriptor in either `className#methodName(params)ret`,
         * `className#methodName`, or Dalvik/DexKit `Lcom/foo/Bar;->methodName(params)ret` format.
         */
        fun parseMethodDescriptor(descriptor: String): DexMethodDescriptor? {
            val trimmed = descriptor.trim()
            if (trimmed.isEmpty()) return null

            val classPart: String
            val memberPart: String
            val arrowIdx = trimmed.indexOf("->")
            val hashIdx = trimmed.indexOf('#')
            when {
                hashIdx > 0 -> {
                    classPart = trimmed.substring(0, hashIdx)
                    memberPart = trimmed.substring(hashIdx + 1)
                }
                arrowIdx > 0 -> {
                    classPart = trimmed.substring(0, arrowIdx)
                    memberPart = trimmed.substring(arrowIdx + 2)
                }
                else -> return null
            }

            val className = descriptorToClassName(classPart)
            if (className.isBlank() || memberPart.isBlank()) return null

            val openParen = memberPart.indexOf('(')
            if (openParen < 0) {
                return DexMethodDescriptor(
                    className = className,
                    methodName = memberPart,
                    paramDescriptors = null,
                    returnDescriptor = null
                )
            }

            val closeParen = memberPart.indexOf(')', startIndex = openParen + 1)
            if (closeParen < 0) return null

            val methodName = memberPart.substring(0, openParen)
            if (methodName.isBlank()) return null

            val paramsRaw = memberPart.substring(openParen + 1, closeParen)
            val returnRaw = memberPart.substring(closeParen + 1).ifBlank { null }
            val parsedParams = parseJvmTypeDescriptors(paramsRaw) ?: return null

            return DexMethodDescriptor(
                className = className,
                methodName = methodName,
                paramDescriptors = parsedParams,
                returnDescriptor = returnRaw
            )
        }

        /**
         * Parses a field descriptor in `className#fieldName`, `className#fieldName:typeSign`,
         * or Dalvik/DexKit `Lcom/foo/Bar;->fieldName:typeSign` format.
         */
        fun parseFieldDescriptor(descriptor: String): DexFieldDescriptor? {
            val trimmed = descriptor.trim()
            if (trimmed.isEmpty()) return null

            val classPart: String
            val memberPart: String
            val arrowIdx = trimmed.indexOf("->")
            val hashIdx = trimmed.indexOf('#')
            when {
                hashIdx > 0 -> {
                    classPart = trimmed.substring(0, hashIdx)
                    memberPart = trimmed.substring(hashIdx + 1)
                }
                arrowIdx > 0 -> {
                    classPart = trimmed.substring(0, arrowIdx)
                    memberPart = trimmed.substring(arrowIdx + 2)
                }
                else -> return null
            }

            val className = descriptorToClassName(classPart)
            if (className.isBlank() || memberPart.isBlank()) return null

            val colonIdx = memberPart.indexOf(':')
            return if (colonIdx > 0) {
                val fieldName = memberPart.substring(0, colonIdx)
                val typeDesc = memberPart.substring(colonIdx + 1).ifBlank { null }
                if (fieldName.isBlank()) null else DexFieldDescriptor(className, fieldName, typeDesc)
            } else {
                DexFieldDescriptor(className, memberPart, null)
            }
        }

        /**
         * Converts a Java [Class] into its JVM type descriptor (e.g. `Int::class.javaPrimitiveType` -> `"I"`,
         * `String::class.java` -> `"Ljava/lang/String;"`, `ByteArray::class.java` -> `"[B"`).
         */
        fun toJvmTypeDescriptor(clazz: Class<*>): String {
            return when {
                clazz == Void.TYPE -> "V"
                clazz == Boolean::class.javaPrimitiveType -> "Z"
                clazz == Byte::class.javaPrimitiveType -> "B"
                clazz == Short::class.javaPrimitiveType -> "S"
                clazz == Char::class.javaPrimitiveType -> "C"
                clazz == Int::class.javaPrimitiveType -> "I"
                clazz == Long::class.javaPrimitiveType -> "J"
                clazz == Float::class.javaPrimitiveType -> "F"
                clazz == Double::class.javaPrimitiveType -> "D"
                clazz.isArray -> "[${toJvmTypeDescriptor(clazz.componentType!!)}"
                else -> "L${clazz.name.replace('.', '/')};"
            }
        }

        /**
         * Normalizes either a JVM descriptor (`Lcom/foo/Bar;`) or a binary class name (`com.foo.Bar`)
         * into a standard binary class name.
         */
        fun descriptorToClassName(descriptorOrName: String): String {
            val trimmed = descriptorOrName.trim()
            return when {
                trimmed.startsWith("L") && trimmed.endsWith(";") && trimmed.length > 2 ->
                    trimmed.substring(1, trimmed.length - 1).replace('/', '.')
                trimmed.contains('/') && !trimmed.startsWith("[") ->
                    trimmed.replace('/', '.')
                else -> trimmed
            }
        }

        /**
         * Parses a concatenated JVM parameter descriptor string (e.g. `ILjava/lang/String;[B`)
         * into individual type descriptors.
         */
        fun parseJvmTypeDescriptors(paramsSegment: String): List<String>? {
            val result = ArrayList<String>()
            var idx = 0
            val len = paramsSegment.length
            while (idx < len) {
                val start = idx
                while (idx < len && paramsSegment[idx] == '[') {
                    idx++
                }
                if (idx >= len) return null
                when (paramsSegment[idx]) {
                    'Z', 'B', 'C', 'S', 'I', 'J', 'F', 'D', 'V' -> {
                        idx++
                        result.add(paramsSegment.substring(start, idx))
                    }
                    'L' -> {
                        val semi = paramsSegment.indexOf(';', startIndex = idx + 1)
                        if (semi < 0) return null
                        idx = semi + 1
                        result.add(paramsSegment.substring(start, idx))
                    }
                    else -> return null
                }
            }
            return result
        }

        /**
         * Resolves a JVM type descriptor (`"I"`, `"[B"`, `"Ljava/lang/String;"`) or binary class name
         * to a [Class] using [classLoader].
         */
        fun resolveType(classLoader: ClassLoader, descriptorOrName: String): Class<*>? {
            val trimmed = descriptorOrName.trim()
            if (trimmed.isEmpty()) return null
            return when (trimmed) {
                "V", "void" -> Void.TYPE
                "Z", "boolean" -> Boolean::class.javaPrimitiveType
                "B", "byte" -> Byte::class.javaPrimitiveType
                "S", "short" -> Short::class.javaPrimitiveType
                "C", "char" -> Char::class.javaPrimitiveType
                "I", "int" -> Int::class.javaPrimitiveType
                "J", "long" -> Long::class.javaPrimitiveType
                "F", "float" -> Float::class.javaPrimitiveType
                "D", "double" -> Double::class.javaPrimitiveType
                else -> {
                    val binaryName = when {
                        trimmed.startsWith("[") -> trimmed.replace('/', '.')
                        else -> descriptorToClassName(trimmed)
                    }
                    try {
                        Class.forName(binaryName, false, classLoader)
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
        }

        /**
         * Resolves a cached class name or descriptor to a [Class].
         */
        fun resolveClass(classLoader: ClassLoader, descriptorOrName: String): Class<*>? {
            return resolveType(classLoader, descriptorOrName)
        }

        /**
         * Resolves a cached method descriptor (`class#method(desc)` or `Lcom/foo;->m()V`)
         * to an accessible [Method].
         */
        fun resolveMethod(
            classLoader: ClassLoader,
            descriptor: String,
            includeSuperclasses: Boolean = true
        ): Method? {
            val parsed = parseMethodDescriptor(descriptor) ?: return null
            val clazz = resolveClass(classLoader, parsed.className) ?: return null
            val paramClasses = parsed.paramDescriptors?.let { descs ->
                descs.map { resolveType(classLoader, it) ?: return null }
            }
            val returnClass = if (parsed.returnDescriptor != null) {
                resolveType(classLoader, parsed.returnDescriptor) ?: return null
            } else {
                null
            }

            return ReflectionMatcher.findMethodBySignature(
                clazz = clazz,
                returnType = returnClass,
                paramTypes = paramClasses,
                exactReturn = true,
                exactParams = true,
                name = parsed.methodName,
                includeSuperclasses = includeSuperclasses
            )
        }

        /**
         * Resolves a cached constructor descriptor (`class#<init>(desc)V`) to an accessible [Constructor].
         */
        fun resolveConstructor(classLoader: ClassLoader, descriptor: String): Constructor<*>? {
            val parsed = parseMethodDescriptor(descriptor) ?: return null
            if (parsed.methodName != "<init>") return null
            val clazz = resolveClass(classLoader, parsed.className) ?: return null
            val paramClasses = parsed.paramDescriptors?.let { descs ->
                descs.map { resolveType(classLoader, it) ?: return null }
            } ?: return null
            return ReflectionMatcher.findConstructorMatching(clazz, paramClasses, exact = true)
        }

        /**
         * Resolves a cached field descriptor (`class#field` or `class#field:typeDesc`)
         * to an accessible [Field].
         */
        fun resolveField(
            classLoader: ClassLoader,
            descriptor: String,
            includeSuperclasses: Boolean = true
        ): Field? {
            val parsed = parseFieldDescriptor(descriptor) ?: return null
            val clazz = resolveClass(classLoader, parsed.className) ?: return null
            val expectedType = if (parsed.typeDescriptor != null) {
                resolveType(classLoader, parsed.typeDescriptor) ?: return null
            } else {
                null
            }
            return ReflectionMatcher.findField(clazz, includeSuperclasses) { field ->
                field.name == parsed.fieldName &&
                    (expectedType == null || field.type == expectedType)
            }
        }
    }
}
