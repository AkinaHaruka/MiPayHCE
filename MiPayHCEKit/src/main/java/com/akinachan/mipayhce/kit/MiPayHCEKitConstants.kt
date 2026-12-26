package com.akinachan.mipayhce.kit

object MiPayHCEKitConstants {
    const val API_VERSION = 1

    const val ACTION_MODULE_SERVICE = "com.akinachan.mipayhce.kit.ACTION_MODULE_SERVICE"

    const val META_DATA_VERSION = "com.akinachan.mipayhce.kit.version"
    const val META_DATA_NAME = "com.akinachan.mipayhce.kit.name"
    const val META_DATA_DESCRIPTION = "com.akinachan.mipayhce.kit.description"
    const val META_DATA_STATIC_SCOPE = "com.akinachan.mipayhce.kit.static_scope"
    const val META_DATA_RECOMMENDED_SCOPE = "com.akinachan.mipayhce.kit.recommended_scope"

    const val RESULT_OK = 0
    const val RESULT_ERR_NOT_CONNECTED = -1
    const val RESULT_ERR_INVALID_ARGUMENT = -2
    const val RESULT_ERR_MISSING_COMPONENT = -3
    const val RESULT_ERR_SCOPE_DENIED = -4
    const val RESULT_ERR_UNAUTHORIZED = -5
    const val RESULT_ERR_TSM_UNAVAILABLE = -6
    const val RESULT_ERR_LAUNCH_FAILED = -7
    const val RESULT_ERR_REMOTE = -8
}
