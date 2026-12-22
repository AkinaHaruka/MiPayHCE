package com.akinachan.mipayhce.xposed.nfc

object NciNativeBridge {
    private val loaded: Boolean = try {
        System.loadLibrary("mipayhce_nci")
        true
    } catch (_: Throwable) {
        false
    }

    /**
     * Calls NFA_SetConfig(0x33 / LA_NFCID1, len, uid).
     * Pass null or empty ByteArray to restore/use standard Android/NCI random UID.
     * Returns 0 (NFA_STATUS_OK) on success, -100 if native library failed to load,
     * or negative error code if symbol resolution or validation failed.
     */
    fun setUid(uid: ByteArray?): Int {
        if (!loaded) return -100
        return try {
            nativeSetUid(uid)
        } catch (_: Throwable) {
            -101
        }
    }

    @JvmStatic
    private external fun nativeSetUid(uidBytes: ByteArray?): Int
}
