package com.akinachan.mipayhce.xposed

import android.util.Log
import com.akinachan.mipayhce.xposed.adapter.SystemAdapterRegistry
import com.akinachan.mipayhce.xposed.core.nfc.NfcFeatureController
import com.akinachan.mipayhce.xposed.core.wallet.WalletFeatureController
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

class MiPayHceModule : XposedModule() {

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        val process = param.processName
        val adapter = SystemAdapterRegistry.resolve()
        if (adapter == null) {
            log(Log.WARN, TAG, "No matching SystemAdapter found for process: $process; detaching")
            detach()
            return
        }
        if (process !in adapter.nfcPackages && process !in adapter.walletPackages) {
            detach()
            return
        }
        log(Log.INFO, TAG, "Loaded in process: $process (adapter=${adapter.id}, ${adapter.displayName})")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        val adapter = SystemAdapterRegistry.resolve() ?: return
        val pkg = param.packageName

        if (pkg in adapter.nfcPackages) {
            log(Log.INFO, TAG, "Installing NFC hooks in $pkg (adapter=${adapter.id}, ${adapter.displayName})")
            NfcFeatureController(this, adapter, adapter.createNfcPort(this)).install(param.classLoader)
        }
        if (pkg in adapter.walletPackages) {
            log(Log.INFO, TAG, "Installing Wallet hooks in $pkg (adapter=${adapter.id}, ${adapter.displayName})")
            WalletFeatureController(this, adapter, adapter.createWalletPort(this)).install(param.classLoader)
        }
    }

    companion object {
        const val TAG = "MiPayHCE"
    }
}
