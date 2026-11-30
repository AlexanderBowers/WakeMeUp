package com.cloudydaygames.wakemeup

import android.content.Context
import android.util.Log
import com.cloudydaygames.wakemeup.shared.DataLayer
import com.cloudydaygames.wakemeup.shared.HistoryStore
import com.cloudydaygames.wakemeup.shared.SettingsStore
import com.cloudydaygames.wakemeup.shared.SleepEvent
import kotlinx.coroutines.launch
import java.time.ZonedDateTime

/** Single entry point for "sleep detected": checks window + cooldown, alerts, logs, tells the phone. */
object AlertDispatcher {
    private const val TAG = "WakeMeUpAlert"
    const val COOLDOWN_MILLIS = 15 * 60 * 1000L

    @Synchronized
    fun trigger(context: Context, source: String, detail: String = "", isTest: Boolean = false) {
        val app = context.applicationContext
        val settings = SettingsStore(app).load()
        val prefs = app.getSharedPreferences("wake_me_up_watch_state", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()

        if (!isTest) {
            val blocked = when {
                !settings.monitoringEnabled -> "monitoring off"
                !settings.isActiveAt(ZonedDateTime.now()) -> "outside active window"
                now - prefs.getLong("lastAlert", 0L) < COOLDOWN_MILLIS -> "cooldown"
                else -> null
            }
            if (blocked != null) {
                DebugLog.event(app, "alert_suppressed", "$source: $blocked")
                return
            }
            prefs.edit().putLong("lastAlert", now).apply()
        }

        Log.i(TAG, "ALERT from $source: $detail")
        DebugLog.event(app, if (isTest) "alert_test" else "alert", "$source: $detail")
        AlertPlayer.play(app, settings, if (isTest) "Test alert" else "Sleep detected")

        val event = SleepEvent(now, source, detail, isTest)
        HistoryStore(app).add(event)
        WatchScope.launch { DataLayer.putEvent(app, event) }
    }
}
