package com.akinachan.mipayhce.kit

import com.akinachan.mipayhce.BuildConfig

object KitProtocol {
    val MIN_SUPPORTED_VERSION: Int = BuildConfig.KIT_PROTOCOL_MIN_VERSION
    val MAX_SUPPORTED_VERSION: Int = BuildConfig.KIT_PROTOCOL_MAX_VERSION
    val CURRENT_PROTOCOL_VERSION: Int = MAX_SUPPORTED_VERSION

    fun isVersionCompatible(version: Int?): Boolean {
        return version != null && version in MIN_SUPPORTED_VERSION..MAX_SUPPORTED_VERSION
    }

    fun supportedVersionRangeLabel(): String {
        return if (MIN_SUPPORTED_VERSION == MAX_SUPPORTED_VERSION) {
            "v$MIN_SUPPORTED_VERSION"
        } else {
            "v$MIN_SUPPORTED_VERSION–v$MAX_SUPPORTED_VERSION"
        }
    }
}
