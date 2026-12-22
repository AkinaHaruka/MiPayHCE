package com.akinachan.mipayhce.xposed.common

import org.json.JSONArray

object ReflectUtils {
    fun getField(target: Any?, name: String): Any? {
        var cls: Class<*>? = target?.javaClass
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

    fun setField(target: Any, name: String, value: Any?): Boolean {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                val f = cls.getDeclaredField(name)
                f.isAccessible = true
                f.set(target, value)
                return true
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            } catch (_: Throwable) {
                return false
            }
        }
        return false
    }

    fun parseHexBytes(hex: String?): ByteArray? {
        if (hex.isNullOrEmpty() || (hex.length != 8 && hex.length != 14 && hex.length != 20)) {
            return null
        }
        return try {
            ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun parseStringSetJson(json: String?): Set<String> {
        if (json.isNullOrBlank()) return emptySet()
        return try {
            val arr = JSONArray(json)
            buildSet {
                for (i in 0 until arr.length()) {
                    val value = arr.optString(i, "").trim()
                    if (value.isNotEmpty()) add(value)
                }
            }
        } catch (_: Throwable) {
            emptySet()
        }
    }
}
