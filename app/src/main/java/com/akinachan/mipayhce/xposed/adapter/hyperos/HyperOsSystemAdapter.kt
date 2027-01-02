package com.akinachan.mipayhce.xposed.adapter.hyperos

import android.os.Build
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.adapter.hyperos.nfc.HyperOsNfcInjector
import com.akinachan.mipayhce.xposed.adapter.hyperos.wallet.HyperOsWalletInjector
import com.akinachan.mipayhce.xposed.core.port.NfcInjectionPort
import com.akinachan.mipayhce.xposed.core.port.SystemAdapter
import com.akinachan.mipayhce.xposed.core.port.WalletInjectionPort
import io.github.libxposed.api.XposedModule

class HyperOsSystemAdapter : SystemAdapter {

    override val id: String = "hyperos"

    override val priority: Int = 40

    override val displayName: String
        get() {
            val osVersion = readSystemProperty(PROP_HYPER_OS_VERSION)
                .ifEmpty { readSystemProperty(PROP_MIUI_VERSION) }
                .ifEmpty { "unknown" }
            return "HyperOS ($osVersion, SDK ${Build.VERSION.SDK_INT})"
        }

    override val nfcPackages: Set<String> = setOf(
        SharedConstants.PKG_ANDROID_NFC,
        SharedConstants.PKG_GOOGLE_NFC
    )

    override val walletPackages: Set<String> = setOf(
        SharedConstants.PKG_TSM_CLIENT
    )

    override fun matches(): Boolean {
        val osVersionName = readSystemProperty(PROP_HYPER_OS_VERSION)
        if (osVersionName.isNotEmpty()) return true

        val osVersionCode = readSystemProperty(PROP_HYPER_OS_VERSION_CODE)
        if (osVersionCode.isNotEmpty()) return true

        val miuiVersionName = readSystemProperty(PROP_MIUI_VERSION)
        return miuiVersionName.equals(HYPER_OS_MIUI_ALIAS, ignoreCase = true)
    }

    override fun createNfcPort(module: XposedModule): NfcInjectionPort = HyperOsNfcInjector(module)

    override fun createWalletPort(module: XposedModule): WalletInjectionPort =
        HyperOsWalletInjector(module)

    companion object {
        private const val PROP_HYPER_OS_VERSION = "ro.mi.os.version.name"
        private const val PROP_HYPER_OS_VERSION_CODE = "ro.mi.os.version.code"
        private const val PROP_MIUI_VERSION = "ro.miui.ui.version.name"
        private const val HYPER_OS_MIUI_ALIAS = "V816"
        private val OS_MAJOR_REGEX = Regex("^OS(\\d+)", RegexOption.IGNORE_CASE)

        internal fun isHyperOs4OrHigher(): Boolean {
            val code = readSystemProperty(PROP_HYPER_OS_VERSION_CODE).toIntOrNull()
            if (code != null) {
                return code >= 4
            }
            val major = OS_MAJOR_REGEX.find(readSystemProperty(PROP_HYPER_OS_VERSION))
                ?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (major != null) {
                return major >= 4
            }
            return Build.VERSION.SDK_INT >= 37
        }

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
