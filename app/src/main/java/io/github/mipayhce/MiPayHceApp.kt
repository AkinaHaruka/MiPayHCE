package io.github.mipayhce

import android.app.Application
import io.github.mipayhce.data.XposedServiceBridge

class MiPayHceApp : Application() {
    override fun onCreate() {
        super.onCreate()
        XposedServiceBridge.init(this)
    }
}
