package com.akinachan.mipayhce.xposed

import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.nfc.NfcServiceHook
import com.akinachan.mipayhce.xposed.tsm.TsmClientHook
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

class MiPayHceModule : XposedModule() {

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        val process = param.processName
        if (process != SharedConstants.PKG_TSM_CLIENT &&
            process != SharedConstants.PKG_ANDROID_NFC &&
            process != SharedConstants.PKG_GOOGLE_NFC
        ) {
            detach()
            return
        }
        log(Log.INFO, TAG, "Loaded in process: $process")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        when (param.packageName) {
            SharedConstants.PKG_TSM_CLIENT -> {
                log(Log.INFO, TAG, "Installing TSM client hooks")
                TsmClientHook(this).install(param.classLoader)
            }

            SharedConstants.PKG_ANDROID_NFC,
            SharedConstants.PKG_GOOGLE_NFC -> {
                log(Log.INFO, TAG, "Installing NFC service hooks in ${param.packageName}")
                NfcServiceHook(this).install(param.classLoader)
            }
        }
    }

    companion object {
        const val TAG = "MiPayHCE"
    }
}
