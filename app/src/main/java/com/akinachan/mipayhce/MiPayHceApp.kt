package com.akinachan.mipayhce

import android.app.Application
import com.akinachan.mipayhce.data.XposedServiceBridge

class MiPayHceApp : Application() {
    override fun onCreate() {
        super.onCreate()
        XposedServiceBridge.init(this)
    }
}
