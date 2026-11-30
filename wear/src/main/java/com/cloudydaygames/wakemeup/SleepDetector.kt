package com.cloudydaygames.wakemeup

import com.cloudydaygames.wakemeup.shared.Sensitivity
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Heart-rate + stillness sleep detector. Pure Kotlin (no Android types) so it can be unit-tested.
 *
 * Samples are grouped into one-minute buckets. A minute is "still" when the wrist
 * accelerometer barely changes during it. Sleep is reported when:
 *
 *  1. the last [Sensitivity.stillMinutes] completed minutes are still (one fidget allowed), and
 *  2. the average heart rate over those minutes is at least [Sensitivity.hrDropPercent]
 *     below your awake baseline (median HR of recent minutes when you were moving).
 *
 * With no baseline yet, it falls back to: still for twice as long AND HR under [FALLBACK_MAX_HR].
 */
class SleepDetector(var sensitivity: Sensitivity) {

    data class Result(
        val triggered: Boolean,
        val stillMinutes: Int,
        val baselineHr: Int?,
        val recentHr: Int?,
        val detail: String
    )

    private class Minute(val index: Long) {
        var hrSum = 0.0
        var hrCount = 0
        // Welford running variance of accelerometer magnitude
        var accN = 0
        var accMean = 0.0
        var accM2 = 0.0

        val hr: Double? get() = if (hrCount > 0) hrSum / hrCount else null
        val accStdDev: Double? get() = if (accN >= MIN_ACCEL_SAMPLES) sqrt(accM2 / (accN - 1)) else null
    }

    private val minutes = ArrayDeque<Minute>()
    /** Minutes before this index are ignored for the stillness streak (set after an alert). */
    private var streakFloor = Long.MIN_VALUE

    private fun bucket(timeMillis: Long): Minute {
        val idx = timeMillis / 60_000L
        val last = minutes.lastOrNull()
        if (last != null && last.index == idx) return last
        if (last != null && idx < last.index) {
            // Late (batched) sample: find its bucket if we still have it.
            return minutes.lastOrNull { it.index == idx } ?: last
        }
        return Minute(idx).also {
            minutes.addLast(it)
            while (minutes.size > HISTORY_MINUTES) minutes.removeFirst()
        }
    }

    fun onHeartRate(bpm: Float, timeMillis: Long) {
        if (bpm < MIN_VALID_HR || bpm > MAX_VALID_HR) return
        bucket(timeMillis).apply { hrSum += bpm; hrCount++ }
    }

    /** [magnitude] = sqrt(x²+y²+z²) of one accelerometer sample, in m/s². */
    fun onAccelerometer(magnitude: Double, timeMillis: Long) {
        bucket(timeMillis).apply {
            accN++
            val d = magnitude - accMean
            accMean += d / accN
            accM2 += d * (magnitude - accMean)
        }
    }

    /** Call after an alert so the same still period doesn't immediately re-trigger. */
    fun markTriggered(nowMillis: Long) {
        streakFloor = nowMillis / 60_000L
    }

    fun reset() {
        minutes.clear()
        streakFloor = Long.MIN_VALUE
    }

    val lastHeartRate: Int?
        get() = minutes.lastOrNull { it.hr != null }?.hr?.roundToInt()

    private fun isStill(m: Minute): Boolean? = m.accStdDev?.let { it < sensitivity.motionThreshold }

    fun evaluate(nowMillis: Long): Result {
        val nowIdx = nowMillis / 60_000L
        // Only completed minutes, newest first.
        val done = minutes.filter { it.index < nowIdx }.asReversed()

        // ---- stillness streak (consecutive minutes, one fidget allowed) ----
        var streak = 0
        var fidgets = 0
        var expected = nowIdx - 1
        for (m in done) {
            if (m.index != expected) break            // gap = no data = can't claim still
            if (m.index < streakFloor) break
            when (isStill(m)) {
                true -> streak++
                false -> if (streak > 0 && fidgets < 1) { fidgets++; streak++ } else break
                null -> break
            }
            expected--
        }
        val streakMinutes = done.take(streak)

        // ---- awake baseline: median HR of recent moving minutes, else minutes before the streak ----
        val recent = done.filter { it.index >= nowIdx - BASELINE_WINDOW_MINUTES }
        val movingHr = recent.filter { isStill(it) == false }.mapNotNull { it.hr }
        val beforeStreakHr = done.drop(streak).filter { it.index >= nowIdx - BASELINE_WINDOW_MINUTES }.mapNotNull { it.hr }
        val baseline = when {
            movingHr.size >= MIN_BASELINE_MINUTES -> median(movingHr)
            beforeStreakHr.size >= MIN_BASELINE_MINUTES * 2 -> median(beforeStreakHr)
            else -> null
        }

        val required = sensitivity.stillMinutes
        val window = streakMinutes.take(required)
        val windowHr = window.mapNotNull { it.hr }
        val recentHr = if (windowHr.isNotEmpty()) windowHr.average() else null

        fun result(triggered: Boolean, detail: String) = Result(
            triggered, streak, baseline?.roundToInt(), recentHr?.roundToInt() ?: lastHeartRate, detail
        )

        if (streak < required) return result(false, "Still $streak/$required min")
        if (recentHr == null || windowHr.size < required / 2) return result(false, "Still, but not enough heart-rate data")

        if (baseline != null) {
            val limit = baseline * (1 - sensitivity.hrDropPercent / 100.0)
            return if (recentHr <= limit) {
                result(true, "Still for $streak min, HR ${recentHr.roundToInt()} vs awake ${baseline.roundToInt()} bpm")
            } else {
                result(false, "Still, HR ${recentHr.roundToInt()} not below ${limit.roundToInt()} bpm")
            }
        }

        return if (streak >= required * 2 && recentHr <= FALLBACK_MAX_HR) {
            result(true, "Still for $streak min, HR ${recentHr.roundToInt()} bpm (no baseline yet)")
        } else {
            result(false, "Still, learning your awake heart rate")
        }
    }

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }

    companion object {
        const val HISTORY_MINUTES = 180
        const val BASELINE_WINDOW_MINUTES = 120
        const val MIN_BASELINE_MINUTES = 5
        const val MIN_ACCEL_SAMPLES = 10
        const val MIN_VALID_HR = 30f
        const val MAX_VALID_HR = 220f
        const val FALLBACK_MAX_HR = 60.0
    }
}
