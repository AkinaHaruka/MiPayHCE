package com.akinachan.mipayhce.xposed.core.port

import android.content.Context
import com.akinachan.mipayhce.xposed.common.nfc.NciNativeBridge
import com.akinachan.mipayhce.xposed.core.nfc.state.ActiveHceTarget

interface NfcInjectionPort {
    fun install(classLoader: ClassLoader, listener: NfcEventListener)
    fun isSystemWalletSelected(): Boolean
    fun reapplyRouting(action: RoutingAction, reason: String)
    fun sendApduResponse(data: ByteArray)

    fun setCustomUid(uidBytes: ByteArray?): Int = NciNativeBridge.setUid(uidBytes)
    fun setCustomAts(atsBytes: ByteArray?): Int = NciNativeBridge.setAts(atsBytes)
    fun setCeT4tWildcardPreselect(enabled: Boolean): Int = NciNativeBridge.setCeT4tWildcardPreselect(enabled)
    fun resetRadioIdentity(reason: String) {}
    fun onDefaultCardRfActivated(target: ActiveHceTarget) {}
}

interface NfcEventListener {
    fun onNfcServiceReady(context: Context)
    fun getActiveTarget(): ActiveHceTarget?
    fun onSystemWalletChanged(isSystemWalletSelected: Boolean)
    fun onRfSessionActivated()
    fun onApduReceived(apdu: ByteArray): Boolean
    fun onRfSessionDeactivated()
}
