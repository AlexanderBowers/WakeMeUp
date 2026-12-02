package com.cloudydaygames.wakemeup.shared

import com.google.android.gms.wearable.DataMap
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

enum class AlertMode(val label: String) {
    VIBRATE_ONLY("Vibrate"),
    SOUND_ONLY("Sound"),
    BOTH("Vibrate + Sound")
}

enum class VibrationPattern(val label: String, val timings: LongArray, val amplitudes: IntArray) {
    PULSE("Pulse", longArrayOf(0, 500, 250, 500, 250, 500), intArrayOf(0, 255, 0, 255, 0, 255)),
    STACCATO("Staccato", longArrayOf(0, 150, 100, 150, 100, 150, 100, 150), intArrayOf(0, 255, 0, 255, 0, 255, 0, 255)),
    RAMP("Ramp", longArrayOf(0, 300, 150, 400, 150, 600), intArrayOf(0, 100, 0, 180, 0, 255))
}

/**
 * How eager the heart-rate + quietness detector is.
 *
 * @param windowMinutes   how far back the detector looks
 * @param quietPercent    share of that window that must be quiet (tossing and turning is fine)
 * @param hrDropPercent   how far heart rate must fall below your awake baseline
 * @param motionThreshold accelerometer std-dev (m/s²) below which a minute counts as "quiet"
 */
enum class Sensitivity(
    val label: String,
    val windowMinutes: Int,
    val quietPercent: Int,
    val hrDropPercent: Int,
    val motionThreshold: Double
) {
    HIGH("High (alerts sooner)", 10, 75, 8, 0.20),
    MEDIUM("Medium", 15, 80, 10, 0.15),
    LOW("Low (fewer false alarms)", 20, 85, 12, 0.10)
}

inline fun <reified T : Enum<T>> enumOr(name: String?, default: T): T =
    runCatching { enumValueOf<T>(name ?: "") }.getOrDefault(default)

/** Everything the user can configure. Synced both ways between watch and phone. */
data class WakeSettings(
    val monitoringEnabled: Boolean = false,
    val startMinute: Int = 9 * 60,
    val endMinute: Int = 17 * 60,
    val daysMask: Int = WEEKDAYS_MASK,
    val alertMode: AlertMode = AlertMode.VIBRATE_ONLY,
    val vibrationPattern: VibrationPattern = VibrationPattern.PULSE,
    val sensitivity: Sensitivity = Sensitivity.MEDIUM,
    val useHeartRateDetector: Boolean = true,
    val useSystemSleepSignal: Boolean = true,
    val phoneAlarm: Boolean = true,
    /** Wearer's heart rate barely changes (e.g. some medications): detect on movement only. */
    val hrFlat: Boolean = false,
    /** Vibrate at full strength (plus sound, if on) until the wearer dismisses it. For heavy sleepers. */
    val persistentAlarm: Boolean = true,
    /** Wall-clock time of the last edit; the newer copy wins when syncing. */
    val updatedAt: Long = 0L
) {
    fun isDayActive(day: DayOfWeek) = (daysMask and dayBit(day)) != 0

    fun withDayToggled(day: DayOfWeek) = copy(daysMask = daysMask xor dayBit(day))

    /** True when [time] falls inside the active window on an active day. */
    fun isActiveAt(time: ZonedDateTime): Boolean {
        val minute = time.hour * 60 + time.minute
        return when {
            startMinute == endMinute -> isDayActive(time.dayOfWeek)              // all day
            startMinute < endMinute -> isDayActive(time.dayOfWeek) && minute in startMinute until endMinute
            // Overnight window (e.g. 22:00–06:00) belongs to the day it started on.
            minute >= startMinute -> isDayActive(time.dayOfWeek)
            minute < endMinute -> isDayActive(time.dayOfWeek.minus(1))
            else -> false
        }
    }

    /** The next moment the window opens or closes after [now], or null if it never will. */
    fun nextWindowChange(now: ZonedDateTime): ZonedDateTime? {
        val current = isActiveAt(now)
        val today = now.truncatedTo(ChronoUnit.DAYS)
        return (0..8L).flatMap { d ->
            val day = today.plusDays(d)
            listOf(day, day.with(LocalTime.of(startMinute / 60, startMinute % 60)), day.with(LocalTime.of(endMinute / 60, endMinute % 60)))
        }
            .filter { it.isAfter(now) }
            .sorted()
            .firstOrNull { isActiveAt(it) != current }
    }

    fun windowLabel(): String = if (startMinute == endMinute) "All day" else "${fmt(startMinute)}–${fmt(endMinute)}"

    fun toDataMap() = DataMap().apply {
        putBoolean("monitoringEnabled", monitoringEnabled)
        putInt("startMinute", startMinute)
        putInt("endMinute", endMinute)
        putInt("daysMask", daysMask)
        putString("alertMode", alertMode.name)
        putString("vibrationPattern", vibrationPattern.name)
        putString("sensitivity", sensitivity.name)
        putBoolean("useHeartRateDetector", useHeartRateDetector)
        putBoolean("useSystemSleepSignal", useSystemSleepSignal)
        putBoolean("phoneAlarm", phoneAlarm)
        putBoolean("hrFlat", hrFlat)
        putBoolean("persistentAlarm", persistentAlarm)
        putLong("updatedAt", updatedAt)
    }

    companion object {
        fun dayBit(day: DayOfWeek) = 1 shl day.value
        val WEEKDAYS_MASK = (1..5).fold(0) { acc, d -> acc or (1 shl d) }

        fun fmt(minuteOfDay: Int) = "%02d:%02d".format(minuteOfDay / 60, minuteOfDay % 60)

        fun fromDataMap(m: DataMap) = WakeSettings(
            monitoringEnabled = m.getBoolean("monitoringEnabled", false),
            startMinute = m.getInt("startMinute", 9 * 60),
            endMinute = m.getInt("endMinute", 17 * 60),
            daysMask = m.getInt("daysMask", WEEKDAYS_MASK),
            alertMode = enumOr(m.getString("alertMode"), AlertMode.VIBRATE_ONLY),
            vibrationPattern = enumOr(m.getString("vibrationPattern"), VibrationPattern.PULSE),
            sensitivity = enumOr(m.getString("sensitivity"), Sensitivity.MEDIUM),
            useHeartRateDetector = m.getBoolean("useHeartRateDetector", true),
            useSystemSleepSignal = m.getBoolean("useSystemSleepSignal", true),
            phoneAlarm = m.getBoolean("phoneAlarm", true),
            hrFlat = m.getBoolean("hrFlat", false),
            persistentAlarm = m.getBoolean("persistentAlarm", true),
            updatedAt = m.getLong("updatedAt", 0L)
        )
    }
}

/** What the watch is doing right now; published by the watch, shown on the phone. */
data class WatchStatus(
    val monitoringEnabled: Boolean = false,
    val inWindow: Boolean = false,
    val detectorRunning: Boolean = false,
    val lastHeartRate: Int = 0,
    val baselineHeartRate: Int = 0,
    val stillMinutes: Int = 0,
    /** Empty when all is well; otherwise a short user-facing problem (e.g. missing permission). */
    val problem: String = "",
    val updatedAt: Long = 0L
) {
    fun toDataMap() = DataMap().apply {
        putBoolean("monitoringEnabled", monitoringEnabled)
        putBoolean("inWindow", inWindow)
        putBoolean("detectorRunning", detectorRunning)
        putInt("lastHeartRate", lastHeartRate)
        putInt("baselineHeartRate", baselineHeartRate)
        putInt("stillMinutes", stillMinutes)
        putString("problem", problem)
        putLong("updatedAt", updatedAt)
    }

    companion object {
        fun fromDataMap(m: DataMap) = WatchStatus(
            monitoringEnabled = m.getBoolean("monitoringEnabled", false),
            inWindow = m.getBoolean("inWindow", false),
            detectorRunning = m.getBoolean("detectorRunning", false),
            lastHeartRate = m.getInt("lastHeartRate", 0),
            baselineHeartRate = m.getInt("baselineHeartRate", 0),
            stillMinutes = m.getInt("stillMinutes", 0),
            problem = m.getString("problem") ?: "",
            updatedAt = m.getLong("updatedAt", 0L)
        )
    }
}

/** One detection (or test) event. */
data class SleepEvent(
    val timeMillis: Long,
    val source: String,
    val detail: String = "",
    val isTest: Boolean = false
) {
    fun toDataMap() = DataMap().apply {
        putLong("timeMillis", timeMillis)
        putString("source", source)
        putString("detail", detail)
        putBoolean("isTest", isTest)
    }

    companion object {
        const val SOURCE_DETECTOR = "Heart rate + movement"
        const val SOURCE_SYSTEM = "Wear OS sleep detection"
        const val SOURCE_TEST = "Test alert"

        fun fromDataMap(m: DataMap) = SleepEvent(
            timeMillis = m.getLong("timeMillis", 0L),
            source = m.getString("source") ?: "",
            detail = m.getString("detail") ?: "",
            isTest = m.getBoolean("isTest", false)
        )
    }
}
