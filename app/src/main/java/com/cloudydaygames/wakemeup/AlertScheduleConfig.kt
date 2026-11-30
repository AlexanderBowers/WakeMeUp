package com.cloudydaygames.wakemeup

import android.content.Context
import java.time.DayOfWeek
import java.time.ZonedDateTime

enum class AlertMode(val label: String) {
    VIBRATE_ONLY("Vibrate"),
    SOUND_ONLY("Sound"),
    BOTH("Vibrate + Sound")
}

enum class VibrationPattern(val label: String, val timings: LongArray, val amplitudes: IntArray) {
    PULSE(
        "Pulse",
        longArrayOf(0, 500, 250, 500, 250, 500),
        intArrayOf(0, 255, 0, 255, 0, 255)
    ),
    STACCATO(
        "Staccato",
        longArrayOf(0, 150, 100, 150, 100, 150, 100, 150),
        intArrayOf(0, 255, 0, 255, 0, 255, 0, 255)
    ),
    RAMP(
        "Ramp",
        longArrayOf(0, 300, 150, 400, 150, 600),
        intArrayOf(0, 100, 0, 180, 0, 255)
    )
}

class AlertScheduleConfig(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("wake_me_up_prefs", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_START_MINUTE = "start_minute_of_day"
        private const val KEY_END_MINUTE = "end_minute_of_day"
        private const val KEY_DAYS_MASK = "active_days_mask"
        private const val KEY_THRESHOLD = "confidence_threshold"
        private const val KEY_MODE = "alert_mode"
        private const val KEY_PATTERN = "vibration_pattern"
        private const val KEY_ENABLED = "monitoring_enabled"
        private const val KEY_LAST_ALERT = "last_alert_millis"

        const val DEFAULT_THRESHOLD = 75
        const val COOLDOWN_MILLIS = 15 * 60 * 1000L
        private const val DEFAULT_START = 8 * 60
        private const val DEFAULT_END = 12 * 60

        fun dayToMask(day: DayOfWeek): Int = 1 shl day.value
        private val DEFAULT_MASK = (1..5).fold(0) { acc, d -> acc or (1 shl d) } // Mon-Fri
    }

    // ---- Monitoring state ----
    var isMonitoringEnabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(v) = prefs.edit().putBoolean(KEY_ENABLED, v).apply()

    // ---- Schedule ----
    fun getStartHour(): Int = prefs.getInt(KEY_START_MINUTE, DEFAULT_START) / 60
    fun getEndHour(): Int = prefs.getInt(KEY_END_MINUTE, DEFAULT_END) / 60

    fun setStartHour(hour: Int) =
        prefs.edit().putInt(KEY_START_MINUTE, Math.floorMod(hour, 24) * 60).apply()

    fun setEndHour(hour: Int) =
        prefs.edit().putInt(KEY_END_MINUTE, Math.floorMod(hour, 24) * 60).apply()

    fun isDayActive(day: DayOfWeek): Boolean =
        (prefs.getInt(KEY_DAYS_MASK, DEFAULT_MASK) and dayToMask(day)) != 0

    fun toggleDay(day: DayOfWeek) {
        val mask = prefs.getInt(KEY_DAYS_MASK, DEFAULT_MASK) xor dayToMask(day)
        prefs.edit().putInt(KEY_DAYS_MASK, mask).apply()
    }

    // ---- Alert settings ----
    fun getConfidenceThreshold(): Int = prefs.getInt(KEY_THRESHOLD, DEFAULT_THRESHOLD)
    fun saveConfidenceThreshold(value: Int) =
        prefs.edit().putInt(KEY_THRESHOLD, value.coerceIn(50, 95)).apply()

    fun getAlertMode(): AlertMode =
        runCatching { AlertMode.valueOf(prefs.getString(KEY_MODE, null) ?: "") }
            .getOrDefault(AlertMode.VIBRATE_ONLY)

    fun saveAlertMode(mode: AlertMode) = prefs.edit().putString(KEY_MODE, mode.name).apply()

    fun getVibrationPattern(): VibrationPattern =
        runCatching { VibrationPattern.valueOf(prefs.getString(KEY_PATTERN, null) ?: "") }
            .getOrDefault(VibrationPattern.PULSE)

    fun saveVibrationPattern(p: VibrationPattern) = prefs.edit().putString(KEY_PATTERN, p.name).apply()

    // ---- Cooldown (Sleep API reports roughly every 10 min; don't re-buzz every report) ----
    fun isInCooldown(nowMillis: Long = System.currentTimeMillis()): Boolean =
        nowMillis - prefs.getLong(KEY_LAST_ALERT, 0L) < COOLDOWN_MILLIS

    fun markAlerted(nowMillis: Long = System.currentTimeMillis()) =
        prefs.edit().putLong(KEY_LAST_ALERT, nowMillis).apply()

    // ---- Schedule check ----
    fun isAlertPermittedNow(): Boolean {
        val now = ZonedDateTime.now()
        if (!isDayActive(now.dayOfWeek)) return false

        val minute = now.hour * 60 + now.minute
        val start = prefs.getInt(KEY_START_MINUTE, DEFAULT_START)
        val end = prefs.getInt(KEY_END_MINUTE, DEFAULT_END)

        return when {
            start == end -> true                 // same hour = all day
            start < end -> minute in start until end
            else -> minute >= start || minute < end   // overnight window
        }
    }
}
