package com.akinachan.mipayhce.data.model

import org.json.JSONObject

data class UidProfile(
    val id: String,
    val name: String,
    val uidHex: String
) {
    val byteLength: Int
        get() = uidHex.length / 2

    fun formattedHex(): String {
        return uidHex.chunked(2).joinToString(" ")
    }

    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("uidHex", uidHex)
    }

    companion object {
        fun normalizeHex(raw: String): String {
            return raw.replace(Regex("[^0-9A-Fa-f]"), "").uppercase()
        }

        fun isValidHex(hex: String): Boolean {
            return (hex.length == 8 || hex.length == 14 || hex.length == 20) &&
                hex.all { it in '0'..'9' || it in 'A'..'F' }
        }

        fun fromJsonObject(obj: JSONObject): UidProfile? {
            val id = obj.optString("id", "").takeIf { it.isNotEmpty() } ?: return null
            val hex = normalizeHex(obj.optString("uidHex", ""))
            if (!isValidHex(hex)) return null
            val name = obj.optString("name", "").ifBlank { hex.chunked(2).joinToString(" ") }
            return UidProfile(id = id, name = name, uidHex = hex)
        }
    }
}
