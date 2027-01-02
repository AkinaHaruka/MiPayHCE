package com.akinachan.mipayhce.xposed.adapter.hyperos.nfc

import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.core.port.NfcEventListener
import io.github.libxposed.api.XposedModule

/**
 * External callers (e.g. MiNfcAdapter.getSeRouting() from com.miui.tsmclient) must see
 * the real system default wallet setting, otherwise DoubleClickActivity prompts to set
 * Mi Wallet as default. Also observe setSeRouting(int) so switching to HCE Wallet
 * suspends MiPayHCE and restores native Android behavior (routing, UID/ATS, RF_ON).
 */
internal class HyperOsSeRoutingBridge(private val module: XposedModule) {

    fun install(
        classLoader: ClassLoader,
        nfcServiceClass: Class<*>,
        listener: NfcEventListener,
        runBypassingDefaultSeSpoof: (() -> Any?) -> Any?,
        setWalletSwitchBypass: (Boolean) -> Unit,
        isSystemWalletSelected: () -> Boolean
    ) {
        var getSeRoutingHooked = false
        var setSeRoutingHooked = false

        try {
            val miNfcAdapterClass = classLoader.loadClass("com.android.nfc.NfcService\$MiNfcAdapterService")
            val (nextGet, nextSet) = tryHookSeRoutingMethods(
                candidateClass = miNfcAdapterClass,
                getHooked = getSeRoutingHooked,
                setHooked = setSeRoutingHooked,
                listener = listener,
                runBypassingDefaultSeSpoof = runBypassingDefaultSeSpoof,
                setWalletSwitchBypass = setWalletSwitchBypass,
                isSystemWalletSelected = isSystemWalletSelected
            )
            getSeRoutingHooked = nextGet
            setSeRoutingHooked = nextSet
        } catch (t: Throwable) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "Direct MiNfcAdapterService lookup failed, falling back to declaredClasses",
                t
            )
        }

        if (!getSeRoutingHooked || !setSeRoutingHooked) {
            for (innerClass in nfcServiceClass.declaredClasses) {
                try {
                    val (nextGet, nextSet) = tryHookSeRoutingMethods(
                        candidateClass = innerClass,
                        getHooked = getSeRoutingHooked,
                        setHooked = setSeRoutingHooked,
                        listener = listener,
                        runBypassingDefaultSeSpoof = runBypassingDefaultSeSpoof,
                        setWalletSwitchBypass = setWalletSwitchBypass,
                        isSystemWalletSelected = isSystemWalletSelected
                    )
                    getSeRoutingHooked = nextGet
                    setSeRoutingHooked = nextSet
                } catch (_: Throwable) {
                }
                if (getSeRoutingHooked && setSeRoutingHooked) break
            }
        }

        if (!getSeRoutingHooked) {
            module.log(Log.WARN, MiPayHceModule.TAG, "getSeRouting() not found in NfcService inner classes")
        }
        if (!setSeRoutingHooked) {
            module.log(Log.WARN, MiPayHceModule.TAG, "setSeRouting(int) not found in NfcService inner classes")
        }
    }

    private fun tryHookSeRoutingMethods(
        candidateClass: Class<*>,
        getHooked: Boolean,
        setHooked: Boolean,
        listener: NfcEventListener,
        runBypassingDefaultSeSpoof: (() -> Any?) -> Any?,
        setWalletSwitchBypass: (Boolean) -> Unit,
        isSystemWalletSelected: () -> Boolean
    ): Pair<Boolean, Boolean> {
        var nextGetHooked = getHooked
        var nextSetHooked = setHooked

        if (!nextGetHooked) {
            candidateClass.declaredMethods.firstOrNull {
                it.name == "getSeRouting" && it.parameterTypes.isEmpty()
            }?.let { getSeRouting ->
                module.hook(getSeRouting).intercept { chain ->
                    runBypassingDefaultSeSpoof { chain.proceed() }
                }
                nextGetHooked = true
                module.log(
                    Log.INFO,
                    MiPayHceModule.TAG,
                    "Installed getSeRouting() bypass on ${candidateClass.simpleName}"
                )
            }
        }

        if (!nextSetHooked) {
            candidateClass.declaredMethods.firstOrNull {
                it.name == "setSeRouting" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            }?.let { setSeRouting ->
                module.hook(setSeRouting).intercept { chain ->
                    val seId = (chain.getArg(0) as? Int) ?: -1
                    setWalletSwitchBypass(true)
                    val result = try {
                        chain.proceed()
                    } finally {
                        setWalletSwitchBypass(false)
                    }
                    val nowMiWallet = isSystemWalletSelected()
                    module.log(
                        Log.INFO,
                        MiPayHceModule.TAG,
                        "System wallet changed: seId=$seId, isMiWallet=$nowMiWallet"
                    )
                    listener.onSystemWalletChanged(nowMiWallet)
                    result
                }
                nextSetHooked = true
                module.log(
                    Log.INFO,
                    MiPayHceModule.TAG,
                    "Installed setSeRouting(int) listener on ${candidateClass.simpleName}"
                )
            }
        }

        return nextGetHooked to nextSetHooked
    }
}
