package com.saravi.camera

import android.app.Application

class SaraviApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        lateinit var instance: SaraviApp
            private set
    }
}
