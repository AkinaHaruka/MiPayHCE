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
            val majorLabel = if (isHyperOs4OrHigher()) "4" else "3"
            val versionLabel = readSystemProperty(PROP_HYPER_OS_VERSION)
                .ifEmpty { readSystemProperty(PROP_MIUI_VERSION) }
                .ifEmpty { "unknown" }
            return "HyperOS $majorLabel ($versionLabel, SDK ${Build.VERSION.SDK_INT})"
        }

    override val nfcPackages: Set<String> = setOf(
        SharedConstants.PKG_ANDROID_NFC,
        SharedConstants.PKG_GOOGLE_NFC
    )

    override val walletPackages: Set<String> = setOf(
        SharedConstants.PKG_TSM_CLIENT
    )

    override fun matches(): Boolean {
        return readSystemProperty(PROP_HYPER_OS_VERSION).isNotEmpty() ||
            readSystemProperty(PROP_MIUI_VERSION).isNotEmpty()
    }

    override fun createNfcPort(module: XposedModule): NfcInjectionPort = HyperOsNfcInjector(module)

    override fun createWalletPort(module: XposedModule): WalletInjectionPort =
        HyperOsWalletInjector(module, resolveSymbols())

    private fun resolveSymbols(): HyperOsSymbols {
        return if (isHyperOs4OrHigher()) {
            HyperOsSymbols.HYPER_OS_4
        } else {
            HyperOsSymbols.HYPER_OS_3
        }
    }

    companion object {
        private const val PROP_HYPER_OS_VERSION = "ro.mi.os.version.name"
        private const val PROP_MIUI_VERSION = "ro.miui.ui.version.name"
        private val OS_MAJOR_REGEX = Regex("^OS(\\d+)", RegexOption.IGNORE_CASE)

        internal fun isHyperOs4OrHigher(): Boolean {
            val osVersion = readSystemProperty(PROP_HYPER_OS_VERSION)
            val major = OS_MAJOR_REGEX.find(osVersion)?.groupValues?.getOrNull(1)?.toIntOrNull()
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
