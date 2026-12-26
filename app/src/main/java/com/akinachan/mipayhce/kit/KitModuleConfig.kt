package com.akinachan.mipayhce.kit

import android.content.ComponentName
import org.json.JSONArray
import org.json.JSONObject

enum class KitScopeMode {
    STATIC,
    RECOMMENDED,
    UNRESTRICTED
}

object KitScopeMatcher {

    fun normalizeEntry(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        return if ('/' in trimmed) {
            val component = ComponentName.unflattenFromString(trimmed) ?: return null
            val pkg = component.packageName.trim()
            val cls = component.className.trim()
            if (pkg.isEmpty() || cls.isEmpty()) null else "$pkg/$cls"
        } else {
            if (trimmed.any { it.isWhitespace() }) null else trimmed
        }
    }

    fun normalizeServiceKey(serviceKey: String?): String? {
        val normalized = normalizeEntry(serviceKey) ?: return null
        return normalized.takeIf { '/' in it }
    }

    fun parseRawEntries(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',', ';', '\n', '\r')
            .mapNotNull(::normalizeEntry)
            .distinct()
    }

    fun parseEntries(entries: Collection<String>): List<String> =
        entries.mapNotNull(::normalizeEntry).distinct()

    fun parseEntries(entries: Array<String>?): List<String> =
        entries?.mapNotNull(::normalizeEntry)?.distinct().orEmpty()

    fun matches(scopeEntries: Collection<String>, serviceKey: String): Boolean {
        val normalizedServiceKey = normalizeServiceKey(serviceKey) ?: return false
        val servicePackage = normalizedServiceKey.substringBefore('/')
        for (rawEntry in scopeEntries) {
            val entry = normalizeEntry(rawEntry) ?: continue
            if ('/' in entry) {
                if (entry == normalizedServiceKey) return true
            } else {
                if (entry == servicePackage) return true
            }
        }
        return false
    }

    fun extractAllowedPackages(selectedServiceKeys: Collection<String>): Set<String> {
        val packages = LinkedHashSet<String>()
        for (rawKey in selectedServiceKeys) {
            val normalized = normalizeServiceKey(rawKey) ?: continue
            val pkg = normalized.substringBefore('/')
            if (pkg.isNotEmpty()) {
                packages.add(pkg)
            }
        }
        return packages
    }
}

data class KitModuleConfig(
    val packageName: String,
    val serviceClassName: String,
    val enabled: Boolean = false,
    val selectedServiceKeys: Set<String> = emptySet()
) {
    val moduleKey: String
        get() = "$packageName/$serviceClassName"

    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("serviceClassName", serviceClassName)
        put("enabled", enabled)
        put("selectedServiceKeys", JSONArray().apply {
            selectedServiceKeys.forEach { put(it) }
        })
    }

    companion object {
        fun fromJsonObject(obj: JSONObject): KitModuleConfig? {
            val packageName = obj.optString("packageName", "").trim().takeIf { it.isNotEmpty() }
                ?: return null
            val serviceClassName = obj.optString("serviceClassName", "").trim().takeIf { it.isNotEmpty() }
                ?: return null
            val keysArray = obj.optJSONArray("selectedServiceKeys")
            val selectedKeys = LinkedHashSet<String>()
            if (keysArray != null) {
                for (i in 0 until keysArray.length()) {
                    val rawKey = keysArray.optString(i, "").trim()
                    val normalized = KitScopeMatcher.normalizeServiceKey(rawKey)
                        ?: rawKey.takeIf { it.isNotEmpty() }
                    if (normalized != null) {
                        selectedKeys.add(normalized)
                    }
                }
            }
            return KitModuleConfig(
                packageName = packageName,
                serviceClassName = serviceClassName,
                enabled = obj.optBoolean("enabled", false),
                selectedServiceKeys = selectedKeys
            )
        }

        fun listToJson(modules: List<KitModuleConfig>): String {
            val arr = JSONArray()
            modules.forEach { arr.put(it.toJsonObject()) }
            return arr.toString()
        }

        fun listFromJson(json: String?): List<KitModuleConfig> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(json)
                buildList {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        fromJsonObject(item)?.let(::add)
                    }
                }
            } catch (_: Throwable) {
                emptyList()
            }
        }
    }
}
