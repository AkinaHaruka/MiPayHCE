package com.akinachan.mipayhce.xposed.adapter.aosp

object AospNfcRoutingConstants {
    const val ROUTE_HOST = 0
    const val ROUTE_ESE = 1

    // 0x01 (screen-on unlocked) | 0x08 (screen-off unlocked) | 0x10 (screen-on locked) | 0x20 (screen-off locked)
    const val POWER_STATE_HOST_ALL = 0x39
    const val HOST_DEFAULT_ROUTE_ENTRY = (ROUTE_HOST shl 8) or POWER_STATE_HOST_ALL

    const val AID_INFO_EXACT = 0x00
    const val AID_INFO_PREFIX = 0x10
    const val AID_INFO_SUBSET = 0x20
}
