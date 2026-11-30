package com.cloudydaygames.wakemeup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.cloudydaygames.wakemeup.shared.SettingsStore

/** Restarts monitoring after a reboot or app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val settings = SettingsStore(context).load()
        if (settings.monitoringEnabled) Monitoring.apply(context, settings)
    }
}
