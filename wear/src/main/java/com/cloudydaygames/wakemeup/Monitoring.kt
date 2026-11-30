package com.cloudydaygames.wakemeup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import com.cloudydaygames.wakemeup.shared.DataLayer
import com.cloudydaygames.wakemeup.shared.SettingsStore
import com.cloudydaygames.wakemeup.shared.WakeSettings
import com.cloudydaygames.wakemeup.shared.WatchStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.ZonedDateTime

/** App-lifetime scope for fire-and-forget Data Layer writes. */
val WatchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** Starts/stops everything on the watch to match the current [WakeSettings]. */
object Monitoring {
    private const val TAG = "WakeMeUpMonitoring"
    private const val START_NOTIFICATION_ID = 3001
    private const val START_CHANNEL_ID = "wake_me_up_setup"

    /** User changed settings on the watch: save, tell the phone, apply. */
    fun updateFromWatch(context: Context, s: WakeSettings) {
        val stamped = s.copy(updatedAt = System.currentTimeMillis())
        SettingsStore(context).save(stamped)
        WatchScope.launch { DataLayer.putSettings(context.applicationContext, stamped) }
        apply(context, stamped)
    }

    fun apply(context: Context, s: WakeSettings) {
        val app = context.applicationContext

        // System "asleep" signal from Health Services (works without our foreground service).
        if (s.monitoringEnabled && s.useSystemSleepSignal) SleepMonitor.start(app) else SleepMonitor.stop(app)

        if (s.monitoringEnabled) {
            try {
                MonitorService.start(app)
                clearStartPrompt(app)
            } catch (e: Exception) {
                // Android blocks starting a foreground service while the app is in the background
                // (e.g. when the phone turns monitoring on). Ask the user to tap to finish starting.
                Log.w(TAG, "Couldn't start monitor from background", e)
                showStartPrompt(app)
                MonitorService.latest = WatchStatus(
                    monitoringEnabled = true,
                    inWindow = s.isActiveAt(ZonedDateTime.now()),
                    problem = "Tap the notification on your watch to finish starting.",
                    updatedAt = System.currentTimeMillis()
                )
                publishStatus(app)
            }
        } else {
            clearStartPrompt(app)
            if (MonitorService.running) {
                MonitorService.stop(app)   // onDestroy publishes status
            } else {
                MonitorService.latest = WatchStatus(monitoringEnabled = false, updatedAt = System.currentTimeMillis())
                publishStatus(app)
            }
        }
    }

    fun publishStatus(context: Context) {
        val status = if (MonitorService.running) MonitorService.latest else {
            val s = SettingsStore(context).load()
            MonitorService.latest.copy(
                monitoringEnabled = s.monitoringEnabled,
                inWindow = s.isActiveAt(ZonedDateTime.now()),
                detectorRunning = false,
                updatedAt = System.currentTimeMillis()
            )
        }
        WatchScope.launch { DataLayer.putStatus(context.applicationContext, status) }
    }

    private fun showStartPrompt(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(START_CHANNEL_ID, "Setup", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE
        )
        nm.notify(
            START_NOTIFICATION_ID,
            NotificationCompat.Builder(context, START_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Wake Me Up")
                .setContentText("Tap to finish turning on monitoring")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
        )
    }

    private fun clearStartPrompt(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(START_NOTIFICATION_ID)
    }
}
