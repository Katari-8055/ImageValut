package com.imagevault

import android.app.Application
import com.imagevault.sync.Notifications

class ImageVaultApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifications.ensureChannel(this)
    }
}
