package com.imagevault

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.imagevault.sync.Scheduler

/** Re-arms the backup after a reboot or an app update (only if the user already agreed and has not paused). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> Scheduler.start(context)
        }
    }
}
