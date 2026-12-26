package com.akinachan.mipayhce.data.constants

import java.security.MessageDigest

object SharedConstants {
    const val PREFS_GROUP = "mipay_hce_config"
    const val KEY_CARDS_JSON = "injected_cards_json"
    const val KEY_ENHANCED_SERVICES_JSON = "enhanced_hce_services_json"
    const val KEY_ENHANCED_CARDS_CACHE_JSON = "enhanced_hce_cards_cache_json"
    const val KEY_REQUIRE_FP_WHEN_LOCKED = "require_fp_for_unlock_hce"
    const val KEY_FORCED_FP_SERVICES = "forced_fp_hce_services"
    const val KEY_KIT_MODULES_JSON = "kit_modules_json"
    const val LOCAL_COVERS_DIR = "covers"
    const val ENHANCED_COVER_PREFIX = "enh_cover_"

    const val AID_PREFIX = "MIPAY_HCE:"
    const val ENHANCED_AID_PREFIX = "MIPAY_HCE:ENH:"

    const val COVER_WIDTH = 1012
    const val COVER_HEIGHT = 638

    const val ACTION_SET_ACTIVE_HCE = "com.akinachan.mipayhce.ACTION_SET_ACTIVE_HCE"
    const val ACTION_WAKE_ENHANCE_HCE = "com.akinachan.mipayhce.ACTION_WAKE_ENHANCE_HCE"
    const val ACTION_REGISTER_TSM_KIT_BRIDGE = "com.akinachan.mipayhce.ACTION_REGISTER_TSM_KIT_BRIDGE"
    const val EXTRA_ACTIVE = "active"
    const val EXTRA_PACKAGE_NAME = "package_name"
    const val EXTRA_SERVICE_NAME = "service_name"
    const val EXTRA_CARD_ID = "card_id"
    const val EXTRA_SYNTHETIC_AID = "synthetic_aid"
    const val EXTRA_CARD_NAME = "card_name"
    const val EXTRA_AIDS = "aids"
    const val EXTRA_CUSTOM_UID = "custom_uid"
    const val EXTRA_CUSTOM_ATS = "custom_ats"
    const val EXTRA_ENHANCE_AUTHORITY = "enhance_authority"
    const val EXTRA_RESULT_RECEIVER = "result_receiver"
    const val EXTRA_PERSISTENT = "persistent"
    const val EXTRA_TSM_KIT_BRIDGE_BUNDLE = "tsm_kit_bridge_bundle"
    const val EXTRA_TSM_KIT_BRIDGE_BINDER = "tsm_kit_bridge_binder"
    const val EXTRA_TSM_KIT_IDENTITY = "tsm_kit_identity"

    const val KIT_OVERLAY_KEY_CARD_ID = "card_id"
    const val KIT_OVERLAY_KEY_BALANCE_FEN = "balance_fen"
    const val KIT_OVERLAY_KEY_SHOW_RECHARGE = "show_recharge"

    const val PKG_TSM_CLIENT = "com.miui.tsmclient"
    const val PKG_ANDROID_NFC = "com.android.nfc"
    const val PKG_GOOGLE_NFC = "com.google.android.nfc"

    const val ACTIVE_TARGET_TTL_MS = 65_000L

    fun isSyntheticAid(aid: String?): Boolean =
        aid != null && aid.startsWith(AID_PREFIX)

    fun enhancedCoverFileName(serviceKey: String, cardId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$serviceKey::$cardId".toByteArray(Charsets.UTF_8))
        val hex = buildString(16) {
            for (i in 0 until 8) {
                append(((digest[i].toInt() ushr 4) and 0x0F).toString(16))
                append((digest[i].toInt() and 0x0F).toString(16))
            }
        }
        return "${ENHANCED_COVER_PREFIX}${hex}.jpg"
    }

    val PRESET_ACCENT_COLORS = listOf(
        0xFF1A73E8.toInt(), // Material Blue
        0xFF0B57D0.toInt(), // Deep Blue
        0xFF006A6A.toInt(), // Teal
        0xFF146C2E.toInt(), // Emerald
        0xFF6750A4.toInt(), // M3 Violet
        0xFFB3261E.toInt(), // Crimson
        0xFFC25E00.toInt(), // Amber Orange
        0xFF2B2D42.toInt()  // Slate Dark
    )
}
