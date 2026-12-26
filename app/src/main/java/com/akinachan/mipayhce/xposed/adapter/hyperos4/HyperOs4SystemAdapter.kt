package com.akinachan.mipayhce.xposed.adapter.hyperos4

import android.os.Build
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.adapter.hyperos4.nfc.HyperOs4NfcInjector
import com.akinachan.mipayhce.xposed.adapter.hyperos4.wallet.HyperOs4WalletInjector
import com.akinachan.mipayhce.xposed.core.port.NfcInjectionPort
import com.akinachan.mipayhce.xposed.core.port.SystemAdapter
import com.akinachan.mipayhce.xposed.core.port.WalletInjectionPort
import io.github.libxposed.api.XposedModule

class HyperOs4SystemAdapter : SystemAdapter {

    override val id: String = "hyperos4"

    override val priority: Int = 40

    override val displayName: String
        get() {
            val osVersion = readSystemProperty(PROP_HYPER_OS_VERSION)
            val versionLabel = when {
                osVersion.isNotEmpty() -> osVersion
                else -> readSystemProperty(PROP_MIUI_VERSION).ifEmpty { "unknown" }
            }
            return "HyperOS 4 ($versionLabel, SDK ${Build.VERSION.SDK_INT})"
        }

    override val nfcPackages: Set<String> = setOf(
        SharedConstants.PKG_ANDROID_NFC,
        SharedConstants.PKG_GOOGLE_NFC
    )

    override val walletPackages: Set<String> = setOf(
        SharedConstants.PKG_TSM_CLIENT
    )

    override fun matches(): Boolean {
        val osVersion = readSystemProperty(PROP_HYPER_OS_VERSION)
        if (osVersion.isNotEmpty()) {
            val major = OS_MAJOR_REGEX.find(osVersion)?.groupValues?.getOrNull(1)?.toIntOrNull()
            return major != null && major >= 4
        }
        val miuiVersion = readSystemProperty(PROP_MIUI_VERSION)
        return miuiVersion.isNotEmpty() && Build.VERSION.SDK_INT >= 37
    }

    override fun createNfcPort(module: XposedModule): NfcInjectionPort = HyperOs4NfcInjector(module)

    override fun createWalletPort(module: XposedModule): WalletInjectionPort = HyperOs4WalletInjector(module)

    companion object {
        private const val PROP_HYPER_OS_VERSION = "ro.mi.os.version.name"
        private const val PROP_MIUI_VERSION = "ro.miui.ui.version.name"
        private val OS_MAJOR_REGEX = Regex("^OS(\\d+)", RegexOption.IGNORE_CASE)

        private fun readSystemProperty(key: String): String {
            return try {
                val sysProps = Class.forName("android.os.SystemProperties")
                val get = sysProps.getDeclaredMethod("get", String::class.java, String::class.java)
                (get.invoke(null, key, "") as? String).orEmpty().trim()
            } catch (_: Throwable) {
                ""
            }
        }
    }
}
