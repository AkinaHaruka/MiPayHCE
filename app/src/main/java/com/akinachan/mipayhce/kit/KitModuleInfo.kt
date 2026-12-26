package com.akinachan.mipayhce.kit

data class KitModuleInfo(
    val packageName: String,
    val serviceClassName: String,
    val appName: String,
    val moduleName: String,
    val description: String,
    val apiVersion: Int?,
    val isCompatible: Boolean,
    val scopeMode: KitScopeMode,
    val declaredScopes: List<String>
) {
    val uniqueKey: String
        get() = "$packageName/$serviceClassName"
}
