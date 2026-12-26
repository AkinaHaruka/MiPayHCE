package com.akinachan.mipayhce.xposed.core.port

import io.github.libxposed.api.XposedModule

interface SystemAdapter {
    val id: String
    val displayName: String
    val priority: Int get() = 0
    val nfcPackages: Set<String>
    val walletPackages: Set<String>

    fun matches(): Boolean
    fun createNfcPort(module: XposedModule): NfcInjectionPort
    fun createWalletPort(module: XposedModule): WalletInjectionPort
}
