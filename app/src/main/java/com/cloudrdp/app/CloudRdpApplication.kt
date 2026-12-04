package com.cloudrdp.app

import android.app.Application

class CloudRdpApplication : Application() {
    override fun onCreate() {
        CrashDiagnostics.ensureInstalled(this)
        super.onCreate()
        CrashDiagnostics.ensureInstalled(this)
    }
}
