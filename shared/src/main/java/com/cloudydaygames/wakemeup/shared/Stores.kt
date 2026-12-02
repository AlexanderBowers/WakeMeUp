package com.cloudydaygames.wakemeup.shared

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Local copy of [WakeSettings] (and, on the phone, the last [WatchStatus]). */
class SettingsStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("wake_me_up_settings", Context.MODE_PRIVATE)

    fun load(): WakeSettings = WakeSettings(
        monitoringEnabled = prefs.getBoolean("monitoringEnabled", false),
        startMinute = prefs.getInt("startMinute", 9 * 60),
        endMinute = prefs.getInt("endMinute", 17 * 60),
        daysMask = prefs.getInt("daysMask", WakeSettings.WEEKDAYS_MASK),
        alertMode = enumOr(prefs.getString("alertMode", null), AlertMode.VIBRATE_ONLY),
        vibrationPattern = enumOr(prefs.getString("vibrationPattern", null), VibrationPattern.PULSE),
        sensitivity = enumOr(prefs.getString("sensitivity", null), Sensitivity.MEDIUM),
        useHeartRateDetector = prefs.getBoolean("useHeartRateDetector", true),
        useSystemSleepSignal = prefs.getBoolean("useSystemSleepSignal", true),
        phoneAlarm = prefs.getBoolean("phoneAlarm", true),
        hrFlat = prefs.getBoolean("hrFlat", false),
        persistentAlarm = prefs.getBoolean("persistentAlarm", true),
        updatedAt = prefs.getLong("updatedAt", 0L)
    )

    fun save(s: WakeSettings) {
        prefs.edit()
            .putBoolean("monitoringEnabled", s.monitoringEnabled)
            .putInt("startMinute", s.startMinute)
            .putInt("endMinute", s.endMinute)
            .putInt("daysMask", s.daysMask)
            .putString("alertMode", s.alertMode.name)
            .putString("vibrationPattern", s.vibrationPattern.name)
            .putString("sensitivity", s.sensitivity.name)
            .putBoolean("useHeartRateDetector", s.useHeartRateDetector)
            .putBoolean("useSystemSleepSignal", s.useSystemSleepSignal)
            .putBoolean("phoneAlarm", s.phoneAlarm)
            .putBoolean("hrFlat", s.hrFlat)
            .putBoolean("persistentAlarm", s.persistentAlarm)
            .putLong("updatedAt", s.updatedAt)
            .apply()
    }

    /** Saves [incoming] only if it is newer than what we have. Returns true if it was applied. */
    fun saveIfNewer(incoming: WakeSettings): Boolean {
        if (incoming.updatedAt <= load().updatedAt) return false
        save(incoming)
        return true
    }

    fun loadStatus(): WatchStatus? {
        val json = prefs.getString("watchStatus", null) ?: return null
        return runCatching {
            val o = JSONObject(json)
            WatchStatus(
                monitoringEnabled = o.getBoolean("monitoringEnabled"),
                inWindow = o.getBoolean("inWindow"),
                detectorRunning = o.getBoolean("detectorRunning"),
                lastHeartRate = o.getInt("lastHeartRate"),
                baselineHeartRate = o.getInt("baselineHeartRate"),
                stillMinutes = o.getInt("stillMinutes"),
                problem = o.getString("problem"),
                updatedAt = o.getLong("updatedAt")
            )
        }.getOrNull()
    }

    fun saveStatus(s: WatchStatus) {
        val o = JSONObject()
            .put("monitoringEnabled", s.monitoringEnabled)
            .put("inWindow", s.inWindow)
            .put("detectorRunning", s.detectorRunning)
            .put("lastHeartRate", s.lastHeartRate)
            .put("baselineHeartRate", s.baselineHeartRate)
            .put("stillMinutes", s.stillMinutes)
            .put("problem", s.problem)
            .put("updatedAt", s.updatedAt)
        prefs.edit().putString("watchStatus", o.toString()).apply()
    }
}

/** Most-recent-first log of detections. */
class HistoryStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("wake_me_up_history", Context.MODE_PRIVATE)

    fun all(): List<SleepEvent> {
        val arr = runCatching { JSONArray(prefs.getString("events", "[]")) }.getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull { i ->
            runCatching {
                val o = arr.getJSONObject(i)
                SleepEvent(o.getLong("t"), o.getString("s"), o.optString("d"), o.optBoolean("test"))
            }.getOrNull()
        }
    }

    /** Adds [e] unless an event with the same timestamp is already stored. Returns true if added. */
    @Synchronized
    fun add(e: SleepEvent): Boolean {
        val events = all()
        if (events.any { it.timeMillis == e.timeMillis }) return false
        val updated = (listOf(e) + events).sortedByDescending { it.timeMillis }.take(MAX_EVENTS)
        val arr = JSONArray()
        updated.forEach {
            arr.put(JSONObject().put("t", it.timeMillis).put("s", it.source).put("d", it.detail).put("test", it.isTest))
        }
        prefs.edit().putString("events", arr.toString()).apply()
        return true
    }

    fun clear() = prefs.edit().remove("events").apply()

    companion object {
        const val MAX_EVENTS = 200
    }
}
